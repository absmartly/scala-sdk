package com.absmartly.sdk

import io.circe.syntax._
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable.ListBuffer

private[sdk] final case class DeferredEvents(exposures: List[Exposure] = Nil, goals: List[Goal] = Nil) {
  def nonEmpty: Boolean = exposures.nonEmpty || goals.nonEmpty
}

private[sdk] final class PublishBatches(snapshot: PublishEvent, deferred: DeferredEvents, delivered: PublishEvent => Unit) {
  private val target = 9 * 1024 * 1024
  private val limit = 10 * 1024 * 1024
  private val maxCount = math.max(1, 9000 / math.max(1, snapshot.units.size))
  private var exposures = snapshot.exposures
  private var goals = snapshot.goals
  private val rejectedExposures = ListBuffer.empty[Exposure]
  private val rejectedGoals = ListBuffer.empty[Goal]

  private var postponed = Option.empty[DeferredEvents]

  def pendingExposures: List[Exposure] = postponed.fold(exposures)(_.exposures)
  def pendingGoals: List[Goal] = postponed.fold(goals)(_.goals)
  def retry: DeferredEvents = {
    val remaining = if (postponed.isEmpty) deferred else DeferredEvents(exposures, goals)
    DeferredEvents(remaining.exposures ::: rejectedExposures.toList, remaining.goals ::: rejectedGoals.toList)
  }

  private def batch(maxWidth: Int, envelopeSize: Int): PublishEvent = {
    var remaining = target - envelopeSize
    var count = 0

    def fits(bytes: Int, comma: Boolean): Boolean = {
      remaining -= bytes
      if (comma) remaining -= 1
      if (remaining < 0 && count > 0) false
      else {
        count += 1
        true
      }
    }

    val selectedExposures = exposures.takeWhile(e => count < maxWidth && fits(e.asJson.noSpaces.getBytes(UTF_8).length, count > 0))
    val exposureCount = count
    val selectedGoals =
      if (exposures.drop(exposureCount).nonEmpty) Nil
      else goals.takeWhile(g => count < maxWidth && fits(g.asJson.noSpaces.getBytes(UTF_8).length, count > exposureCount))
    snapshot.copy(exposures = selectedExposures, goals = selectedGoals)
  }

  def run(send: Array[Byte] => Unit): Unit = {
    val envelopeSize = Http.encode(snapshot.copy(exposures = Nil, goals = Nil)).length
    if (envelopeSize >= limit) throw ValidationException("Publish metadata exceeds the collector body limit")
    var remoteLimit = maxCount
    var consecutiveRejections = 0
    var firstRejection = Option.empty[Throwable]
    var remoteFailure = Option.empty[ServerException]
    var attemptsLeft = 32

    def reject(part: PublishEvent, error: Throwable): Unit = {
      if (firstRejection.isEmpty) firstRejection = Some(error)
      rejectedExposures ++= part.exposures
      rejectedGoals ++= part.goals
      exposures = exposures.drop(part.exposures.size)
      goals = goals.drop(part.goals.size)
    }

    def hasDeferred = postponed.isEmpty && deferred.nonEmpty

    while (exposures.nonEmpty || goals.nonEmpty || hasDeferred) {
      val drained = exposures.isEmpty && goals.isEmpty
      if (hasDeferred && (drained || consecutiveRejections >= 2 || attemptsLeft == 2)) {
        postponed = Some(DeferredEvents(exposures, goals))
        if (!drained && firstRejection.isEmpty) firstRejection = remoteFailure
        consecutiveRejections = 0
        exposures = deferred.exposures
        goals = deferred.goals
      }
      if (postponed.isDefined && attemptsLeft <= 2) remoteLimit = 1
      remoteFailure.foreach { error =>
        if (attemptsLeft == 0 || consecutiveRejections >= 2) throw error
        attemptsLeft -= 1
      }
      val part =
        if (consecutiveRejections != 0 && goals.nonEmpty) snapshot.copy(exposures = Nil, goals = goals.take(1))
        else batch(remoteLimit, envelopeSize)
      val width = part.exposures.size + part.goals.size
      val body = Http.encode(part)
      if (width == 1 && body.length > limit) {
        reject(part, ValidationException("Publish request exceeds the collector body limit"))
      } else {
        require(width == 1 || body.length <= target)
        try {
          send(body)
          exposures = exposures.drop(part.exposures.size)
          goals = goals.drop(part.goals.size)
          if (consecutiveRejections > 0) remoteLimit = maxCount
          consecutiveRejections = 0
          delivered(part)
        } catch {
          case error: ServerException if error.statusCode == 413 =>
            remoteFailure = Some(error)
            if (width > 1) remoteLimit = width / 2
            else {
              reject(part, error)
              consecutiveRejections += 1
              remoteLimit = 1
            }
        }
      }
    }
    firstRejection.foreach(error => throw error)
  }
}
