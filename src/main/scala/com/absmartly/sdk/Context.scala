package com.absmartly.sdk

import scala.collection.mutable
import scala.concurrent.{ExecutionContext, Future}
import io.circe.Json
import io.circe.syntax._

/**
 * Context - Main API for experiment interaction
 *
 * CRITICAL: This class implements ALL required methods (singular + plural)
 */
class Context(
  sdk: SDK,
  initialData: Option[ContextData],
  initialUnits: Map[String, String],
  options: ContextOptions,
  eventLogger: EventLogger = NoOpEventLogger
)(implicit ec: ExecutionContext) {

  def this(sdk: SDK, data: ContextData, units: Map[String, String], options: ContextOptions, eventLogger: EventLogger)(implicit ec: ExecutionContext) =
    this(sdk, Some(data), units, options, eventLogger)

  private val logger = Logger.safe
  private val lock = new AnyRef

  @volatile private var _ready: Boolean = initialData.isDefined
  @volatile private var _failed: Boolean = false
  @volatile private var _failedError: Option[Throwable] = None
  @volatile private var _finalizationFuture: Option[Future[Unit]] = None
  private val _inflight = mutable.Set[Future[Unit]]()
  @volatile private var _finalized: Boolean = false
  @volatile private var _finalizing: Boolean = false
  private val _readyPromise = scala.concurrent.Promise[Unit]()

  // Data
  private var _data: ContextData = initialData.getOrElse(ContextData(experiments = List.empty))
  // Units passed as method arguments take precedence over ContextOptions.units
  private val _units: mutable.Map[String, Json] =
    mutable.Map((options.units ++ initialUnits).toSeq.map { case (k, v) => k -> Json.fromString(v) }: _*)
  private val _attributes: mutable.ListBuffer[Attribute] = {
    val now = System.currentTimeMillis()
    mutable.ListBuffer(options.attributes.toSeq.map { case (name, value) => Attribute(name, value, now) }: _*)
  }
  private val _overrides: mutable.Map[String, Int] = mutable.Map() ++ options.overrides
  private val _cassignments: mutable.Map[String, Int] = mutable.Map() ++ options.cassignments

  // Event queues
  private val _exposures: mutable.ListBuffer[Exposure] = mutable.ListBuffer()
  private val _goals: mutable.ListBuffer[Goal] = mutable.ListBuffer()
  private var _deferred = DeferredEvents()

  private val _assignments: mutable.Map[String, Context.Cached] = mutable.Map()

  // Experiment indices
  private var _index: Map[String, ExperimentData] = Map.empty
  private var _indexVariables: Map[String, List[ExperimentData]] = Map.empty

  // Assigners for each unit type
  private val _assigners: mutable.Map[String, VariantAssigner] = mutable.Map()

  // Parsed `assignmentRules` per experiment, filled on first use and cleared on every data install
  private val _parsedRules: mutable.Map[String, Option[List[Json]]] = mutable.Map()

  // Per experiment with rules: the rules and environment installed, and a generation number that
  // changes only when those change. Computed once per data install so cached reads compare a Long.
  private var _ruleIdentities: Map[String, (String, String)] = Map.empty
  private var _ruleGenerations: Map[String, Long] = Map.empty
  private var _lastRuleGeneration: Long = 0L

  // Attribute sequence counter for audience re-evaluation
  private var _attrsSeq: Int = 0

  // Initialize
  initialData.foreach { data =>
    _init(data)
    safeLog("ready", _data.asJson)
    _readyPromise.trySuccess(())
  }

  // ======================
  // State Methods
  // ======================

  def isReady(): Boolean = _ready
  def isFailed(): Boolean = _failed
  def isFinalized(): Boolean = _finalized
  def isFinalizing(): Boolean = _finalizing

  /**
   * Completes once the context is ready, whether its data loaded or failed to
   * load (check isFailed()/readyError() for the latter). Never fails.
   */
  def ready(): Future[Unit] = _readyPromise.future

  def setData(data: ContextData): Unit = lock.synchronized {
    _init(data)
    _ready = true
    safeLog("ready", _data.asJson)
    _readyPromise.trySuccess(())
  }

  /**
   * Marks the initial data load as failed. Like the JS SDK, the context becomes
   * ready with empty data (reads return control/defaults) and an "error" event
   * is logged.
   */
  def setDataFailed(error: Option[Throwable] = None): Unit = lock.synchronized {
    _init(ContextData(experiments = List.empty))
    _failed = true
    _failedError = error
    _ready = true
    safeLog("error", Context.errorJson(error.getOrElse(new IllegalStateException("ABsmartly Context failed to load."))))
    _readyPromise.trySuccess(())
  }

  def readyError(): Option[Throwable] = _failedError

  def pending(): Int = lock.synchronized {
    _exposures.length + _goals.length + _deferred.exposures.length + _deferred.goals.length
  }

  def data(): ContextData = lock.synchronized {
    checkReady()
    _data
  }

  def experiments(): List[String] = lock.synchronized {
    checkReady()
    _data.experiments.map(_.name)
  }

  // ======================
  // Units Methods
  // ======================

  def setUnit(unitType: String, uid: String): Unit = lock.synchronized {
    checkNotFinalized()
    require(uid.trim.nonEmpty, s"Unit '$unitType' UID must not be blank.")
    _setUnit(unitType, Json.fromString(uid))
  }

  /** Sets a numeric unit. It is hashed like the JS SDK does (rounded to an integer). */
  def setUnit(unitType: String, uid: Long): Unit = lock.synchronized {
    checkNotFinalized()
    _setUnit(unitType, Json.fromLong(uid))
  }

  def setUnit(unitType: String, uid: Double): Unit = lock.synchronized {
    checkNotFinalized()
    require(!uid.isNaN && !uid.isInfinite, s"Unit '$unitType' UID must be a finite number.")
    _setUnit(unitType, Json.fromDoubleOrNull(uid))
  }

  private def _setUnit(unitType: String, value: Json): Unit = {
    require(unitType.trim.nonEmpty, "Unit type must not be blank")

    _units.get(unitType) match {
      case Some(existing) if existing != value =>
        throw new IllegalStateException(s"Unit '$unitType' UID already set.")
      case _ =>
        _units(unitType) = value
        _assigners.remove(unitType)
        _invalidateRulesResolvedWithoutUnit(unitType)
        val text = Context.unitText(value)
        val maskedUid = if (text.length > 4) s"***${text.takeRight(4)}" else "***"
        logger.debug(s"Set unit '$unitType' = $maskedUid")
    }
  }

  /**
   * A split rule that matched while its unit was missing gave the experiment's
   * no-unit variant. Once the unit is set those assignments are rebuilt, except
   * exposed ones: re-resolving them would queue a second, conflicting exposure.
   */
  private def _invalidateRulesResolvedWithoutUnit(unitType: String): Unit = {
    val stale = _assignments.collect {
      case (name, c) if c.assignment.unitType == unitType && !c.assignment.exposed && c.rule.missingUnit => name
    }
    stale.foreach(_assignments.remove)
  }

  def setUnits(units: Map[String, String]): Unit = {
    units.foreach { case (unitType, uid) => setUnit(unitType, uid) }
  }

  def getUnit(unitType: String): Option[String] = lock.synchronized {
    _units.get(unitType).map(Context.unitText)
  }

  def getUnits(): Map[String, String] = lock.synchronized {
    _units.view.mapValues(Context.unitText).toMap
  }

  /** The unit as it was set: a JSON string, or a JSON number for a numeric unit. */
  def getUnitValue(unitType: String): Option[Json] = lock.synchronized {
    _units.get(unitType)
  }

  def getUnitValues(): Map[String, Json] = lock.synchronized {
    _units.toMap
  }

  // ======================
  // Attributes Methods
  // ======================

  def setAttribute(name: String, value: Json): Unit = lock.synchronized {
    checkNotFinalized()
    require(name.trim.nonEmpty, "Attribute name must not be blank")
    _attributes += Attribute(name, value, System.currentTimeMillis())
    _attrsSeq += 1
    logger.debug(s"Set attribute '$name'")
  }

  def setAttributes(attrs: Map[String, Json]): Unit = {
    attrs.foreach { case (name, value) => setAttribute(name, value) }
  }

  def getAttribute(name: String): Option[Json] = lock.synchronized {
    _attributes.reverseIterator.find(_.name == name).map(_.value)
  }

  def getAttributes(): Map[String, Json] = lock.synchronized {
    val result = mutable.Map[String, Json]()
    _attributes.foreach { attr =>
      result(attr.name) = attr.value
    }
    result.toMap
  }

  /**
   * The non-empty `application` and `environment` names from the SDK client
   * config. The collector attaches the same values to every exposure
   * server-side, so audience filters can target them. Empty or unset names are
   * left out rather than set to "" or null.
   *
   * Exposed as `private[sdk]` only so tests can simulate a client with no
   * environment configured; override it to control the system attributes.
   */
  private[sdk] def systemAttributes: Map[String, Json] =
    Context.buildSystemAttributes(sdk.getConfig.application, sdk.getConfig.environment)

  /**
   * The attribute map audience filters are evaluated against: system values
   * (`application`, `environment`) first, then the user-set attributes layered
   * on top so a user value always wins — including one set after the context
   * was created (the `_attrsSeq` bump invalidates any cached assignment). This
   * map is used for evaluation only; it is never published.
   */
  private def evaluationAttributes(): Map[String, Json] =
    systemAttributes ++ getAttributes()

  /**
   * The environment environment-scoped assignment rules are matched against.
   * `private[sdk]` so tests can simulate a client with no environment.
   */
  private[sdk] def environmentName: Option[String] =
    Option(sdk.getConfig.environment).filter(_.nonEmpty)

  // ======================
  // Override Methods
  // ======================

  def setOverride(experimentName: String, variant: Int): Unit = lock.synchronized {
    _overrides(experimentName) = variant
    _assignments.remove(experimentName)
    logger.debug(s"Override '$experimentName' = $variant")
  }

  def setOverrides(overrides: Map[String, Int]): Unit = {
    overrides.foreach { case (name, variant) => setOverride(name, variant) }
  }

  // ======================
  // Custom Assignment Methods
  // ======================

  def setCustomAssignment(experimentName: String, variant: Int): Unit = lock.synchronized {
    _cassignments(experimentName) = variant
    // A matching rule wins over a custom assignment: keep a rule-won assignment so
    // revalidate re-checks its rule, rather than rebuilding it and exposing it again.
    if (!_assignments.get(experimentName).exists(_.rule.ruleOverride)) _assignments.remove(experimentName)
    logger.debug(s"Custom assignment '$experimentName' = $variant")
  }

  def setCustomAssignments(assignments: Map[String, Int]): Unit = {
    assignments.foreach { case (name, variant) => setCustomAssignment(name, variant) }
  }

  // ======================
  // Treatment Methods
  // ======================

  def treatment(experimentName: String): Int = lock.synchronized {
    checkReady(expectNotFinalized = true)
    val cached = _assign(experimentName)
    _queueExposure(cached)
    cached.assignment.variant
  }

  def peek(experimentName: String): Int = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _assign(experimentName).assignment.variant
  }

  // ======================
  // Variable Methods
  // ======================

  def variableValue(key: String, defaultValue: String): String = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _variableValue(key, defaultValue, queueExposure = true)
  }

  def peekVariableValue(key: String, defaultValue: String): String = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _variableValue(key, defaultValue, queueExposure = false)
  }

  def variableKeys(): Map[String, List[String]] = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _indexVariables.map { case (key, exps) =>
      key -> exps.map(_.name)
    }
  }

  // ======================
  // Custom Fields Methods
  // ======================

  def customFieldValue(experimentName: String, fieldName: String): Option[Json] = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _index.get(experimentName).flatMap { exp =>
      exp.customFieldValues.flatMap { fields =>
        fields.find(_.name == fieldName).map { field =>
          field.`type` match {
            case "number" =>
              field.value.toDoubleOption match {
                case Some(d) if d == d.toLong.toDouble => Json.fromLong(d.toLong)
                case Some(d) => Json.fromDoubleOrNull(d)
                case None => Json.fromString(field.value)
              }
            case "boolean" =>
              scala.util.Try(field.value.toBoolean).toOption match {
                case Some(b) => Json.fromBoolean(b)
                case None => Json.fromString(field.value)
              }
            case "json" =>
              io.circe.parser.parse(field.value).getOrElse(Json.fromString(field.value))
            case _ => Json.fromString(field.value)
          }
        }
      }
    }
  }

  def customFieldKeys(): List[String] = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _index.values.flatMap { exp =>
      exp.customFieldValues.map(_.map(_.name)).getOrElse(List.empty)
    }.toList.distinct
  }

  def customFieldValueType(experimentName: String, fieldName: String): Option[String] = lock.synchronized {
    checkReady(expectNotFinalized = true)
    _index.get(experimentName).flatMap { exp =>
      exp.customFieldValues.flatMap { fields =>
        fields.find(_.name == fieldName).map(_.`type`)
      }
    }
  }

  // ======================
  // Goal Tracking
  // ======================

  def track(goalName: String, properties: Option[Map[String, Json]] = None): Unit = lock.synchronized {
    checkNotFinalized()

    val goal = Goal(
      name = goalName,
      achievedAt = System.currentTimeMillis(),
      properties = if (properties.exists(_.nonEmpty)) properties else None
    )

    _goals += goal

    safeLog(
      "goal",
      Json.obj(
        "name" -> Json.fromString(goal.name),
        "achievedAt" -> Json.fromLong(goal.achievedAt),
        "properties" -> goal.properties.map(p =>
          Json.obj(p.toSeq: _*)
        ).getOrElse(Json.Null)
      )
    )

    logger.debug(s"Tracked goal '$goalName' with ${properties.map(_.size).getOrElse(0)} properties")
  }

  // ======================
  // Publishing & Lifecycle
  // ======================

  def publish(): Future[Unit] = {
    _flush(checkAdmission = true)
  }

  private def _flush(checkAdmission: Boolean = false): Future[Unit] = {
    val done = scala.concurrent.Promise[Unit]()
    val (hashedUnits, exposures, goals, attributes, deferred) = lock.synchronized {
      if (checkAdmission) checkReady(expectNotFinalized = true)
      val e = _exposures.toList
      val g = _goals.toList
      val retry = _deferred
      if (e.nonEmpty || g.nonEmpty || retry.nonEmpty) {
        _deferred = DeferredEvents()
        _exposures.clear()
        _goals.clear()
        _inflight += done.future
      }
      (_getHashedUnits(), e, g, _attributes.toList, retry)
    }

    if (exposures.isEmpty && goals.isEmpty && !deferred.nonEmpty) {
      logger.debug("No events to publish")
      Future.successful(())
    } else {
      logger.debug(s"Publishing ${exposures.length} exposures, ${goals.length} goals")

      val unitsList = hashedUnits.map { case (unitType, hashedUid) => PublishUnit(unitType, hashedUid) }.toList
      val attrOpt = Option(attributes).filter(_.nonEmpty)
      val event = PublishEvent(true, System.currentTimeMillis(), unitsList, exposures, goals, attrOpt)
      val batches = new PublishBatches(event, deferred, part => safeLog("publish", part.asJson))

      def custom(sent: => Future[Unit]): Future[Unit] = {
        val eventJson = event.asJson
        val delivery = sent
        if (delivery == null) Future.failed(new IllegalStateException("ContextPublisher returned a null Future"))
        else delivery.map(_ => safeLog("publish", eventJson))
      }

      val publishFuture =
        try {
          sdk.getConfig.publisher match {
            case Some(p: DefaultContextPublisher) if p.getClass == classOf[DefaultContextPublisher] => p.publishBatches(batches)
            case Some(p) => custom(p.publish(hashedUnits, true, exposures, goals, attrOpt))
            case None if sdk.getClass == classOf[SDK] => sdk.publishBatches(batches)
            case None => custom(sdk.publish(hashedUnits, true, exposures, goals, attrOpt))
          }
        } catch {
          case scala.util.control.NonFatal(e) => Future.failed(e)
        }

      publishFuture.onComplete { result =>
        result.failed.foreach { ex =>
          lock.synchronized {
            _exposures.prependAll(batches.pendingExposures)
            _goals.prependAll(batches.pendingGoals)
            val retry = batches.retry
            _deferred = DeferredEvents(retry.exposures ::: _deferred.exposures, retry.goals ::: _deferred.goals)
          }
          logger.error(s"Publish failed: ${ex.getMessage}", ex)
          safeLog("error", Context.errorJson(ex))
        }
        lock.synchronized { _inflight -= done.future }
        done.complete(result.map(_ => ()))
      }
      done.future
    }
  }

  private def safeLog(eventType: String, data: => Json): Unit = {
    try eventLogger.logEvent(eventType, data)
    catch {
      case scala.util.control.NonFatal(e) =>
        logger.warn(s"Event logger failed for '$eventType' event: ${e.getMessage}")
    }
  }

  def close(): Future[Unit] = finalizeContext()

  def finalizeContext(): Future[Unit] = {
    val finalization = scala.concurrent.Promise[Unit]()
    var earlier: List[Future[Unit]] = Nil
    val existing: Option[Future[Unit]] = lock.synchronized {
      if (_finalized) {
        logger.debug("Context already finalized")
        Some(Future.successful(()))
      } else if (_finalizing && _finalizationFuture.isDefined) {
        logger.warn("Context already finalizing")
        _finalizationFuture
      } else {
        _finalizing = true
        _finalizationFuture = Some(finalization.future)
        earlier = _inflight.toList
        None
      }
    }

    if (existing.isDefined) {
      return existing.get
    }

    val pendingCount = pending()
    logger.info(s"Finalizing context with $pendingCount pending events")

    val flushed = _flush()
    val drained = Future.sequence((flushed :: earlier).map(_.transform(scala.util.Success(_)))).flatMap { results =>
      results.collectFirst { case scala.util.Failure(e) => e } match {
        case Some(e) => Future.failed(e)
        case None => Future.successful(())
      }
    }

    val result = drained.map { _ =>
      lock.synchronized {
        _finalized = true
        _finalizing = false
        _finalizationFuture = None
      }
      safeLog("finalize", Json.Null)
      logger.info("Context finalized successfully")
    }.recoverWith { case ex =>
      lock.synchronized {
        _finalizing = false
        _finalizationFuture = None
      }
      logger.error(s"Finalization failed: ${ex.getMessage}", ex)
      Future.failed(ex)
    }
    finalization.completeWith(result)
    finalization.future
  }

  /**
   * Fetch fresh context data and apply it. On a context whose data fetch failed
   * this is a no-op that succeeds (the failed context is not recovered).
   */
  def refresh(): Unit = {
    lock.synchronized(checkReady(expectNotFinalized = true))
    if (!_failed) {
      val newData =
        try sdk.fetchContextDataBlocking()
        catch {
          case scala.util.control.NonFatal(e) =>
            safeLog("error", Context.errorJson(e))
            throw e
        }
      refresh(newData)
    }
  }

  /**
   * Apply already-fetched context data. Cached assignments are kept; each one
   * is re-validated against the new experiment data on its next read (see
   * isAssignmentValid), so an assignment stays sticky while the experiment's
   * id, unit type, iteration, full-on variant and traffic split are unchanged.
   */
  def refresh(newData: ContextData): Unit = lock.synchronized {
    checkReady(expectNotFinalized = true)
    if (!_failed) {
      _init(newData)
      safeLog("refresh", newData.asJson)
    }
  }

  // ======================
  // Private Methods
  // ======================

  private def _parseConfig(config: Json): Option[Json] = {
    config.asObject match {
      case Some(_) => Some(config)
      case None =>
        config.asString.flatMap { str =>
          io.circe.parser.parse(str).toOption.flatMap { parsed =>
            if (parsed.isObject) Some(parsed) else None
          }
        }
    }
  }

  private def _init(data: ContextData): Unit = {
    _data = data

    val parsedExperiments = data.experiments.map { exp =>
      val parsedVariants = exp.variants.map { variant =>
        variant.config match {
          case Some(cfg) => variant.copy(config = _parseConfig(cfg).orElse(variant.config))
          case None => variant
        }
      }
      exp.copy(variants = parsedVariants)
    }

    _index = parsedExperiments.map(exp => exp.name -> exp).toMap
    _parsedRules.clear()
    _installRuleGenerations(parsedExperiments)

    val varIndex = mutable.Map[String, mutable.ListBuffer[ExperimentData]]()
    parsedExperiments.foreach { exp =>
      exp.variants.zipWithIndex.foreach { case (variant, idx) =>
        variant.config.foreach { config =>
          config.asObject.foreach { obj =>
            obj.keys.foreach { key =>
              varIndex.getOrElseUpdate(key, mutable.ListBuffer()) += exp
            }
          }
        }
      }
    }
    _indexVariables = varIndex.map { case (k, v) => k -> v.toList }.toMap
  }

  private def _installRuleGenerations(experiments: List[ExperimentData]): Unit = {
    val environment = environmentName.getOrElse("")
    val identities = experiments.flatMap { exp =>
      exp.assignmentRules.filter(_.nonEmpty).map(rules => exp.name -> ((rules, environment)))
    }.toMap
    _ruleGenerations = identities.map { case (name, identity) =>
      name -> (if (_ruleIdentities.get(name).contains(identity)) _ruleGenerations(name)
               else { _lastRuleGeneration += 1; _lastRuleGeneration })
    }
    _ruleIdentities = identities
  }

  /** The generation of the experiment's installed rules; 0 when it has none. */
  private def ruleGeneration(exp: ExperimentData): Long =
    if (hasRules(exp)) _ruleGenerations.getOrElse(exp.name, 0L) else 0L

  private def _assign(experimentName: String): Context.Cached = {
    val hasOverride = _overrides.contains(experimentName)
    val hasCustom = _cassignments.contains(experimentName)
    val experiment = _index.get(experimentName)

    _assignments.get(experimentName) match {
      case Some(cached) =>
        revalidate(cached, experiment, hasOverride, hasCustom) match {
          case Some(valid) =>
            if (valid ne cached) storeAssignment(experimentName, valid)
            return valid
          case None =>
        }
      case None =>
    }

    val cached = experiment match {
      case Some(exp) if hasOverride =>
        Context.Cached(
          createAssignmentRaw(
            exp,
            _overrides(experimentName),
            assigned = false,
            eligible = true,
            audienceMismatch = false,
            fullOn = false,
            custom = false,
            overridden = true
          ),
          Context.RuleState.NoRules
        )

      case Some(exp) if hasRules(exp) =>
        val rule = resolveRule(exp, isUnitPinnedMissing = false)
        val ruleState = Context.RuleState(rule.map(_._1), ruleGeneration(exp), rule.exists(_._2))

        rule match {
          // A matching rule wins over audience, traffic, full-on and custom
          // assignment; only an override beats it.
          case Some((variant, _)) =>
            Context.Cached(
              createAssignmentRaw(exp, variant, assigned = false, eligible = true, audienceMismatch = false, fullOn = false, custom = false),
              ruleState
            )
          case None => Context.Cached(assignWithoutRule(exp, hasCustom), ruleState)
        }

      case Some(exp) => Context.Cached(assignWithoutRule(exp, hasCustom), Context.RuleState.NoRules)

      case None =>
        val variant = if (hasOverride) _overrides(experimentName) else 0
        Context.Cached(
          Assignment(
            id = 0,
            name = experimentName,
            unitType = "",
            iteration = 0,
            trafficSplit = List.empty,
            fullOnVariant = 0,
            variant = variant,
            assigned = false,
            exposed = false,
            eligible = true,
            overridden = hasOverride,
            audienceMismatch = false,
            fullOn = false,
            custom = hasCustom,
            attrsSeq = _attrsSeq
          ),
          Context.RuleState.NoRules
        )
    }

    storeAssignment(experimentName, cached)
    cached
  }

  private def assignWithoutRule(exp: ExperimentData, hasCustom: Boolean): Assignment = {
    val audienceMismatch = checkAudienceMismatch(exp)

    if (exp.audienceStrict && audienceMismatch) {
      createAssignmentRaw(exp, 0, assigned = false, eligible = true, audienceMismatch = true, fullOn = false, custom = false)
    } else if (exp.fullOnVariant == 0) {
      _units.get(exp.unitType) match {
        case Some(_) =>
          val assigner = getOrCreateAssigner(exp.unitType)
          val eligible = assigner.assign(exp.trafficSplit, exp.trafficSeedHi, exp.trafficSeedLo) == 1

          if (eligible) {
            if (hasCustom) {
              createAssignmentRaw(
                exp,
                _cassignments(exp.name),
                assigned = true,
                eligible = true,
                audienceMismatch = audienceMismatch,
                fullOn = false,
                custom = true
              )
            } else {
              val variant = assigner.assign(exp.split, exp.seedHi, exp.seedLo)
              createAssignmentRaw(exp, variant, assigned = true, eligible = true, audienceMismatch = audienceMismatch, fullOn = false, custom = false)
            }
          } else {
            createAssignmentRaw(exp, 0, assigned = true, eligible = false, audienceMismatch = audienceMismatch, fullOn = false, custom = false)
          }
        case None =>
          createAssignmentRaw(exp, 0, assigned = true, eligible = false, audienceMismatch = audienceMismatch, fullOn = false, custom = false)
      }
    } else {
      createAssignmentRaw(exp, exp.fullOnVariant, assigned = true, eligible = true, audienceMismatch = audienceMismatch, fullOn = true, custom = false)
    }
  }

  /** Parses an experiment's `assignmentRules`; `private[sdk]` so tests can count parses. */
  private[sdk] def parseRules(assignmentRules: String): Option[List[Json]] = AudienceMatcher.parseRules(assignmentRules)

  /** Writes an assignment-cache entry; `private[sdk]` so tests can count writes. */
  private[sdk] def storeAssignment(experimentName: String, cached: Context.Cached): Unit =
    _assignments(experimentName) = cached

  private def hasRules(exp: ExperimentData): Boolean = exp.assignmentRules.exists(_.nonEmpty)

  /**
   * The variant the experiment's assignment rules give, and whether it was
   * resolved without the experiment's unit. None when no rule matches, when an
   * assign rule's variant is out of bounds, or when a split rule's share count
   * differs from the variant count (both stop rule evaluation, as in the JS SDK).
   * `private[sdk]` so tests can count rule evaluations.
   * A split rule is hashed with the experiment's own seed; without the unit it
   * gives the experiment's no-unit result (the full-on variant, else 0).
   */
  private[sdk] def resolveRule(exp: ExperimentData, isUnitPinnedMissing: Boolean): Option[(Int, Boolean)] = {
    val rules = _parsedRules.getOrElseUpdate(exp.name, exp.assignmentRules.flatMap(parseRules))
    rules.flatMap(new AudienceMatcher(evaluationAttributes()).evaluateRules(_, environmentName)).flatMap {
      case RuleAction.Assign(variant) =>
        if (variant >= 0 && variant < exp.variants.length) Some((variant, false)) else None
      case RuleAction.Split(split) =>
        if (split.length != exp.variants.length) None
        else if (isUnitPinnedMissing || !_units.contains(exp.unitType)) Some((exp.fullOnVariant, true))
        else Some((getOrCreateAssigner(exp.unitType).assign(split, exp.seedHi, exp.seedLo), false))
    }
  }

  /**
   * The cached entry if it is still valid: the same instance when nothing changed,
   * or a refreshed copy after a same-outcome re-evaluation. None when it must be rebuilt.
   */
  private def revalidate(
    cached: Context.Cached,
    experiment: Option[ExperimentData],
    hasOverride: Boolean,
    hasCustom: Boolean
  ): Option[Context.Cached] = {
    val assignment = cached.assignment
    if (hasOverride) {
      Some(cached).filter(_ => assignment.overridden && assignment.variant == _overrides(assignment.name))
    } else {
      experiment match {
        case Some(exp) =>
          // A matching rule wins over a custom assignment, so a custom mismatch is not staleness.
          val baseValid = assignment.id == exp.id &&
            assignment.unitType == exp.unitType &&
            assignment.iteration == exp.iteration &&
            assignment.fullOnVariant == exp.fullOnVariant &&
            assignment.trafficSplit == exp.trafficSplit &&
            (cached.rule.ruleOverride || !hasCustom || _cassignments(assignment.name) == assignment.variant)
          if (baseValid) audienceAndRulesMatch(exp, cached) else None
        case None =>
          // A rule-won assignment came from the experiment's rules, so it is rebuilt once the experiment is gone.
          Some(cached).filter(_ => !assignment.assigned && !cached.rule.ruleOverride)
      }
    }
  }

  private def audienceAndRulesMatch(exp: ExperimentData, cached: Context.Cached): Option[Context.Cached] = {
    val generation = ruleGeneration(exp)
    val rulesChanged = generation != cached.rule.generation

    if (rulesChanged && generation == 0L && cached.rule.ruleOverride) {
      None
    } else if (_attrsSeq > cached.assignment.attrsSeq || rulesChanged) {
      val withRules =
        if (generation != 0L) {
          // An exposed split resolved without its unit keeps resolving as if the unit were
          // still missing, so a unit set afterwards cannot switch the variant already seen.
          val rule = resolveRule(exp, isUnitPinnedMissing = cached.assignment.exposed && cached.rule.missingUnit)
          if (rule.map(_._1) != cached.rule.variant) None
          else Some(cached.rule.copy(variant = rule.map(_._1), missingUnit = rule.exists(_._2), generation = generation))
        } else {
          Some(cached.rule.copy(generation = generation))
        }

      withRules.filter(r => r.ruleOverride || audienceMatches(exp, cached.assignment))
        .map(r => Context.Cached(cached.assignment.copy(attrsSeq = _attrsSeq), r))
    } else {
      Some(cached)
    }
  }

  private def audienceMatches(exp: ExperimentData, assignment: Assignment): Boolean = {
    exp.audience match {
      case Some(aud) if aud.nonEmpty && aud != "null" && aud != "{}" =>
        val matcher = new AudienceMatcher(evaluationAttributes())
        val newAudienceMismatch = matcher.evaluate(Some(aud)) match {
          case Some(result) => !result
          case None => assignment.audienceMismatch
        }
        newAudienceMismatch == assignment.audienceMismatch
      case _ => true
    }
  }

  private def createAssignmentRaw(
    exp: ExperimentData,
    variant: Int,
    assigned: Boolean,
    eligible: Boolean,
    audienceMismatch: Boolean,
    fullOn: Boolean,
    custom: Boolean,
    overridden: Boolean = false
  ): Assignment = {
    Assignment(
      id = exp.id,
      name = exp.name,
      unitType = exp.unitType,
      iteration = exp.iteration,
      trafficSplit = exp.trafficSplit,
      fullOnVariant = exp.fullOnVariant,
      variant = variant,
      assigned = assigned,
      exposed = false,
      eligible = eligible,
      overridden = overridden,
      audienceMismatch = audienceMismatch,
      fullOn = fullOn,
      custom = custom,
      attrsSeq = _attrsSeq
    )
  }

  private def checkAudienceMismatch(exp: ExperimentData): Boolean = {
    exp.audience.exists { aud =>
      if (aud.isEmpty || aud == "null" || aud == "{}") {
        false
      } else {
        val matcher = new AudienceMatcher(evaluationAttributes())
        matcher.evaluate(Some(aud)) match {
          case Some(result) => !result
          case None => false
        }
      }
    }
  }

  private def getOrCreateAssigner(unitType: String): VariantAssigner = {
    _assigners.getOrElseUpdate(
      unitType, {
        new VariantAssigner(_unitHash(unitType))
      }
    )
  }

  private def _variableValue(key: String, defaultValue: String, queueExposure: Boolean): String = {
    _indexVariables.get(key) match {
      case Some(experiments) =>
        // Find the latest non-control experiment with this variable
        var result: Option[String] = None

        experiments.reverse.foreach { exp =>
          val cached = _assign(exp.name)
          if (queueExposure) {
            _queueExposure(cached)
          }
          val assignment = cached.assignment

          if (result.isEmpty && assignment.variant > 0) {
            exp.variants.lift(assignment.variant).flatMap(_.config).foreach { config =>
              config.asObject.flatMap(_.apply(key)).foreach { value =>
                result = Some(value.noSpaces)
              }
            }
          }
        }

        result.getOrElse(defaultValue)
      case None =>
        defaultValue
    }
  }

  private def _queueExposure(cached: Context.Cached): Unit = {
    val assignment = cached.assignment
    if (!assignment.exposed) {
      storeAssignment(assignment.name, cached.copy(assignment = assignment.copy(exposed = true)))

      val exposure = Exposure(
        id = assignment.id,
        name = assignment.name,
        unit = assignment.unitType,
        variant = assignment.variant,
        exposedAt = System.currentTimeMillis(),
        assigned = assignment.assigned,
        eligible = assignment.eligible,
        overridden = assignment.overridden,
        fullOn = assignment.fullOn,
        custom = assignment.custom,
        audienceMismatch = assignment.audienceMismatch,
        ruleOverride = cached.rule.ruleOverride
      )

      _exposures += exposure

      safeLog(
        "exposure",
        Json.obj(
          "id" -> Json.fromInt(exposure.id),
          "name" -> Json.fromString(exposure.name),
          "unit" -> (if (exposure.unit.isEmpty) Json.Null else Json.fromString(exposure.unit)),
          "variant" -> Json.fromInt(exposure.variant),
          "exposedAt" -> Json.fromLong(exposure.exposedAt),
          "assigned" -> Json.fromBoolean(exposure.assigned),
          "eligible" -> Json.fromBoolean(exposure.eligible),
          "overridden" -> Json.fromBoolean(exposure.overridden),
          "fullOn" -> Json.fromBoolean(exposure.fullOn),
          "custom" -> Json.fromBoolean(exposure.custom),
          "audienceMismatch" -> Json.fromBoolean(exposure.audienceMismatch),
          "ruleOverride" -> Json.fromBoolean(exposure.ruleOverride)
        )
      )
    }
  }

  private def _getHashedUnits(): Map[String, String] = {
    _units.keys.map(unitType => unitType -> _unitHash(unitType)).toMap
  }

  private def _unitHash(unitType: String): String =
    _units.get(unitType) match {
      case Some(value) => value.asNumber.map(n => Utils.hashUnit(n.toDouble)).getOrElse(Utils.hashUnit(value.asString.getOrElse("")))
      case None => Utils.hashUnit("")
    }

  private def checkReady(expectNotFinalized: Boolean = false): Unit = {
    if (!_ready) {
      throw new IllegalStateException("ABsmartly Context is not yet ready.")
    }
    if (expectNotFinalized) {
      checkNotFinalized()
    }
  }

  private def checkNotFinalized(): Unit = {
    if (_finalized) {
      throw new IllegalStateException("ABsmartly Context is finalized.")
    }
    if (_finalizing) {
      throw new IllegalStateException("ABsmartly Context is finalizing.")
    }
  }
}

object Context {

  /**
   * Assignment-rule state of a cached assignment, kept out of the public `Assignment`.
   *
   * @param variant     the variant the rules resolved to (None: no rule matched)
   * @param generation  the rule generation it was resolved against (0: no rules); a change re-evaluates
   * @param missingUnit a split rule matched while the experiment's unit was not set
   */
  private[sdk] final case class RuleState(variant: Option[Int], generation: Long, missingUnit: Boolean) {

    /** Whether a rule gave the variant. */
    def ruleOverride: Boolean = variant.isDefined
  }

  private[sdk] object RuleState {
    val NoRules: RuleState = RuleState(variant = None, generation = 0L, missingUnit = false)
  }

  private[sdk] final case class Cached(assignment: Assignment, rule: RuleState)

  private[sdk] def unitText(value: Json): String = value.asString.getOrElse(value.noSpaces)

  /**
   * Builds the system attribute map (`application`, `environment`) that
   * audiences are always evaluated against. A null or empty name is skipped so
   * the key is simply absent rather than evaluating to "" — a filter on a name
   * with no configured value then does not match.
   */
  private[sdk] def buildSystemAttributes(application: String, environment: String): Map[String, Json] = {
    val builder = Map.newBuilder[String, Json]
    if (application != null && application.nonEmpty) builder += "application" -> Json.fromString(application)
    if (environment != null && environment.nonEmpty) builder += "environment" -> Json.fromString(environment)
    builder.result()
  }

  private[sdk] def errorJson(error: Throwable): Json =
    Json.obj("message" -> Option(error.getMessage).map(Json.fromString).getOrElse(Json.Null))
}
