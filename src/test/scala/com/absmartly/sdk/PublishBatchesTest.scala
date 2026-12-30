package com.absmartly.sdk

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.circe.Json
import io.circe.parser.parse
import org.scalatest.BeforeAndAfterEach
import org.scalatest.funsuite.AnyFunSuite

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

class PublishBatchesTest extends AnyFunSuite with BeforeAndAfterEach {
  private var server: HttpServer = _
  private var sdk: SDK = _
  private var context: Context = _
  private val requests = new CopyOnWriteArrayList[List[String]]().asScala
  private val sizes = new CopyOnWriteArrayList[Int]().asScala
  private val attributes = new CopyOnWriteArrayList[List[Json]]().asScala
  @volatile private var respond: Int => Int = _ => 200

  override def beforeEach(): Unit = {
    requests.clear()
    sizes.clear()
    attributes.clear()
    respond = _ => 200
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/context",
      (exchange: HttpExchange) => {
        val bytes = exchange.getRequestBody.readAllBytes()
        val json = parse(new String(bytes, UTF_8)).toOption.get
        sizes += bytes.length
        attributes += json.hcursor.get[List[Json]]("attributes").getOrElse(Nil)
        requests += List("exposures", "goals").flatMap(key => json.hcursor.get[List[Json]](key).toOption.get.map(_.hcursor.get[String]("name").toOption.get))
        val status = if (bytes.length > 10 * 1024 * 1024) 413 else respond(requests.size)
        val body = if (status == 413) "<html>too large</html>" else "{}"
        exchange.sendResponseHeaders(status, body.length.toLong)
        exchange.getResponseBody.write(body.getBytes(UTF_8))
        exchange.close()
      }
    )
    server.start()
    sdk = SDK.create(s"http://127.0.0.1:${server.getAddress.getPort}", "test", "app", "test")
    context = sdk.createContextWith(Map("user" -> "1", "session" -> "2"), ContextData(Nil))
  }

  override def afterEach(): Unit = {
    server.stop(0)
    sdk.close()
  }

  private def publish(): Unit = Await.result(context.publish(), 20.seconds)

  test("drains retained UTF-8 goals after an outage") {
    respond = n => if (n <= 2) 401 else 200
    val payload = Some(Map("text" -> Json.fromString("界" * 1200000)))
    for (i <- 1 to 2) {
      context.track(s"g$i", payload)
      intercept[AuthenticationException](publish())
      assert(context.pending() == i)
    }
    context.track("g3", payload)
    context.track("g4", payload)
    publish()
    assert(requests.drop(2).toList == List(List("g1", "g2"), List("g3", "g4")))
    assert(sizes.forall(_ <= 9 * 1024 * 1024))
    assert(context.pending() == 0)
  }

  test("counts unit fanout and exposures") {
    context.treatment("exposure")
    (0 until 4500).foreach(i => context.track(s"g$i"))
    publish()
    assert(requests.map(_.size).toList == List(4500, 1))
    assert(requests.head.head == "exposure")
    assert(requests.last == List("g4499"))
    context = sdk.createContextWith(Map("user" -> "1", "session" -> "2", "device" -> "3"), ContextData(Nil))
    (0 until 4501).foreach(i => context.track(s"g$i"))
    publish()
    assert(requests.drop(2).map(_.size).toList == List(3000, 1501))
  }

  test("splits on 413 and restores only unconfirmed events before concurrent tracking") {
    respond = {
      case 1 => 413
      case 3 =>
        context.track("new")
        401
      case _ => 200
    }
    context.treatment("exposure")
    List("a", "b", "c").foreach(name => context.track(name))
    intercept[AuthenticationException](publish())
    assert(context.pending() == 3)
    publish()
    assert(requests.toList == List(List("exposure", "a", "b", "c"), List("exposure", "a"), List("b", "c"), List("b", "c", "new")))
    assert(context.pending() == 0)
  }

  test("retains a rejected singleton and still delivers valid events") {
    respond = n => if (n <= 2) 413 else 200
    context.track("bad")
    context.track("ok")
    assert(intercept[ServerException](publish()).statusCode == 413)
    assert(context.pending() == 1)
    publish()
    assert(requests.toList == List(List("bad", "ok"), List("bad"), List("ok"), List("bad")))
  }

  test("reports only accepted batches even when the flush fails") {
    val delivered = new CopyOnWriteArrayList[List[String]]().asScala
    val logger = new EventLogger {
      def logEvent(eventType: String, data: Json): Unit = {
        if (eventType == "publish") {
          delivered += data.hcursor.get[List[Json]]("goals").toOption.get.map(_.hcursor.get[String]("name").toOption.get)
        }
      }
    }
    val configured = new SDK(SDKConfig(sdk.getConfig.endpoint, "test", "app", "test", eventLogger = logger))
    try {
      context = configured.createContextWith(Map("user" -> "1", "session" -> "2"), ContextData(Nil))
      (1 to 4501).foreach(i => context.track(s"goal-$i"))
      publish()
      assert(delivered.map(_.size).toList == List(4500, 1))
      assert(delivered.toList == requests.toList)
      respond = _ => if (requests.last.contains("bad")) 413 else 200
      context.track("bad")
      context.track("ok")
      intercept[ServerException](publish())
      assert(delivered.drop(2).toList == List(List("ok")))
    } finally configured.close()
  }

  test("overlapping rejected flushes retain both events") {
    val started = new CountDownLatch(1)
    respond = _ => if (started.await(10, TimeUnit.SECONDS)) 413 else 500
    context.track("a")
    val first = context.publish()
    context.track("b")
    val second = context.publish()
    started.countDown()
    List(first, second).foreach(f => assert(intercept[ServerException](Await.result(f, 20.seconds)).statusCode == 413))
    assert(context.pending() == 2)
    respond = _ => 200
    publish()
    assert(requests.last.sorted == List("a", "b"))
    assert(context.pending() == 0)
  }

  test("rotates rejected goals behind unattempted retries") {
    respond = _ => if (requests.last.forall(_.startsWith("ok"))) 200 else 413
    List("bad1", "ok1", "bad2", "ok2", "recovering").foreach(name => context.track(name))
    intercept[ServerException](publish())
    assert(context.pending() == 3)
    respond = _ => if (requests.last.exists(_.startsWith("bad"))) 413 else 200
    intercept[ServerException](publish())
    assert(context.pending() == 3)
    intercept[ServerException](publish())
    assert(context.pending() == 2)
    respond = _ => 200
    publish()
    assert(requests.last.sorted == List("bad1", "bad2"))
  }

  test("stops after two consecutive remote singleton rejections") {
    respond = _ => 413
    (0 until 8).foreach(i => context.track(s"g$i"))
    assert(intercept[ServerException](publish()).statusCode == 413)
    assert(requests.map(_.size).toList == List(8, 4, 2, 1, 1))
    assert(context.pending() == 8)
  }

  test("skips local oversize and allows a single event between nine and ten MiB") {
    context.track("bad", Some(Map("text" -> Json.fromString("x" * (10 * 1024 * 1024)))))
    context.track("large", Some(Map("text" -> Json.fromString("x" * (9 * 1024 * 1024)))))
    context.track("ok")
    intercept[ValidationException](publish())
    assert(requests.toList == List(List("large"), List("ok")))
    assert(sizes.head > 9 * 1024 * 1024 && sizes.head <= 10 * 1024 * 1024)
    assert(context.pending() == 1)
  }

  test("the configured default publisher conserves events across seeded failures") {
    val config = sdk.getConfig
    val configured = new SDK(SDKConfig(config.endpoint, "test", "app", "test", publisher = Some(new DefaultContextPublisher(config))))
    try {
      context = configured.createContextWith(Map("user" -> "1", "session" -> "2"), ContextData(Nil))
      (1 to 4501).foreach(i => context.track(s"goal-$i"))
      publish()
      assert(requests.map(_.size).toList == List(4500, 1))
      val random = new scala.util.Random(20261230L)
      val accepted = new CopyOnWriteArrayList[String]().asScala
      respond = { _ =>
        val status = List(413, 401, 200)(random.nextInt(3))
        if (status == 200) accepted ++= requests.last
        status
      }
      for (i <- 1 to 12) {
        context.track(s"event-$i")
        try publish()
        catch {
          case _: AuthenticationException => ()
          case error: ServerException if error.statusCode == 413 => ()
        }
        assert(accepted.size + context.pending() == i)
      }
      respond = { _ =>
        accepted ++= requests.last
        200
      }
      publish()
      assert(accepted.sorted.toList == (1 to 12).map(i => s"event-$i").sorted.toList)
    } finally configured.close()
  }

  test("a default publisher subclass receives one full snapshot through its override") {
    val config = sdk.getConfig
    val calls = new CopyOnWriteArrayList[Int]().asScala
    val publisher = new DefaultContextPublisher(config) {
      override def publish(
        units: Map[String, String],
        hashed: Boolean,
        exposures: List[Exposure],
        goals: List[Goal],
        attributes: Option[List[Attribute]]
      ): scala.concurrent.Future[Unit] = {
        calls += goals.size
        scala.concurrent.Future.successful(())
      }
    }
    val configured = new SDK(SDKConfig(config.endpoint, "test", "app", "test", publisher = Some(publisher)))
    try {
      context = configured.createContextWith(Map("user" -> "1", "session" -> "2"), ContextData(Nil))
      (1 to 4501).foreach(i => context.track(s"goal-$i"))
      publish()
      assert(calls.toList == List(4501))
      assert(requests.isEmpty)
    } finally configured.close()
  }

  test("resumes batching after separated singleton rejections") {
    respond = _ => if (requests.last.exists(_.startsWith("bad"))) 413 else 200
    val tail = (1 to 20).map(i => s"ok-$i").toList
    (List("bad1", "ok", "bad2", "also-ok") ++ tail).foreach(name => context.track(name))
    intercept[ServerException](publish())
    assert(context.pending() == 2)
    assert(requests.last == tail)
  }

  test("accepts exact wire limits including escaped attributes") {
    context.setAttribute("quote", Json.fromString("界\""))
    def send(padding: Int, pair: Boolean): Unit = {
      context.track("x", Some(Map("text" -> Json.fromString("z" * padding))))
      if (pair) context.track("y")
      publish()
    }
    for (pair <- List(true, false)) {
      val limit = (if (pair) 9 else 10) * 1024 * 1024
      send(0, pair)
      val padding = limit - sizes.last
      send(padding, pair)
      assert(sizes.last == limit)
      if (pair) {
        send(padding + 1, pair)
        assert(requests.takeRight(2).toList == List(List("x"), List("y")))
      }
    }
    assert(attributes.size == requests.size)
    attributes.foreach { batch =>
      assert(batch.exists { attr =>
        attr.hcursor.get[String]("name").contains("quote") &&
        attr.hcursor.get[String]("value").contains("界\"")
      })
    }
  }

  test("retries rejected events after unsent and new events") {
    respond = _ => if (requests.last.exists(_.startsWith("bad"))) 413 else 200
    context.treatment("bad exposure")
    context.track("bad goal")
    context.track("good")
    intercept[ServerException](publish())
    val attempts = requests.size
    context.track("new")
    intercept[ServerException](publish())
    assert(requests(attempts) == List("good", "new"))
    assert(context.pending() == 2)
    respond = _ => 200
    publish()
    assert(requests.last == List("bad exposure", "bad goal"))
  }

  test("retries recovered goals under continuous rejection") {
    respond = _ => 413
    context.track("recovering")
    intercept[ServerException](publish())
    val accepted = new CopyOnWriteArrayList[String]().asScala
    respond = _ =>
      if (requests.last.exists(_.startsWith("bad"))) 413
      else {
        accepted ++= requests.last
        200
      }
    for (i <- 0 until 4) {
      context.track(s"valid$i")
      context.track(s"bad-a$i")
      context.track(s"bad-b$i")
      val attempts = requests.size
      intercept[ServerException](publish())
      assert(requests.size - attempts <= 33)
    }
    assert(accepted.sorted.toList == List("recovering", "valid0", "valid1", "valid2", "valid3"))
    assert(context.pending() == 8)
    respond = _ => 200
    publish()
    assert(requests.last.distinct.size == 8)
  }

  test("retries recovered goals behind rejected exposures") {
    respond = _ => 413
    context.track("recovering")
    intercept[ServerException](publish())
    context.treatment("blocked1")
    context.treatment("blocked2")
    intercept[ServerException](publish())
    assert(context.pending() == 3)
    val attempts = requests.size
    respond = _ => if (requests.last == List("recovering")) 200 else 413
    intercept[ServerException](publish())
    assert(context.pending() == 2)
    assert(requests.drop(attempts).contains(List("recovering")))
  }

  test("keeps unattempted retries behind fresh events") {
    respond = _ => if (requests.last.exists(_.startsWith("bad"))) 413 else 200
    for (i <- 0 until 4) {
      context.track(s"bad$i")
      context.track(s"ok$i")
    }
    for (_ <- 1 to 2) {
      intercept[ServerException](publish())
      assert(context.pending() == 4)
    }
    val attempts = requests.size
    context.track("fresh")
    intercept[ServerException](publish())
    assert(requests(attempts) == List("fresh"))
    assert(context.pending() == 4)
    respond = _ => 200
    publish()
    assert(requests.last.sorted == (0 until 4).map(i => s"bad$i").toList)
  }

  test("delivers new goals between rejected exposures") {
    respond = _ => if (requests.last.exists(_.startsWith("bad"))) 413 else 200
    context.treatment("bad1")
    context.treatment("bad2")
    context.track("valid")
    intercept[ServerException](publish())
    assert(requests.contains(List("valid")))
    assert(context.pending() == 2)
  }

  test("reaches individual retries when splitting nearly exhausts the budget") {
    respond = _ => 413
    for (i <- 0 until 4) {
      context.track(s"old-a$i")
      context.track(s"old-b$i")
      intercept[ServerException](publish())
    }
    val start = requests.size
    val accepted = new CopyOnWriteArrayList[String]().asScala
    respond = _ => {
      val batch = requests.last
      if (batch.exists(_.startsWith("bad")) || (batch.size > 1 && batch.head.startsWith("old"))) 413
      else {
        accepted ++= batch
        200
      }
    }
    for (i <- 0 until 27) {
      context.track(if (Set(2, 6, 8, 22).contains(i)) s"bad$i" else s"valid$i")
    }
    intercept[ServerException](publish())
    assert(requests.size - start <= 33)
    assert(accepted.exists(_.startsWith("old")))
    assert(accepted.size + context.pending() == 35)
  }

  test("reserves recovery attempts before the budget runs out") {
    respond = _ => 413
    context.track("recovering")
    intercept[ServerException](publish())
    val start = requests.size
    respond = _ => if (requests.last.size > 1) 413 else 200
    (0 until 64).foreach(i => context.track(s"g$i"))
    intercept[ServerException](publish())
    assert(requests.size - start <= 33)
    val accepted = requests.drop(start).filter(_.size == 1).flatten.toList
    assert(accepted.last == "recovering")
    assert(accepted.size + context.pending() == 65)
    respond = _ => 200
    publish()
    assert((accepted ++ requests.last).distinct.size == 65)
    assert(accepted.size + requests.last.size == 65)
  }

  test("bounds requests when only singletons succeed") {
    respond = _ => if (requests.last.size > 1) 413 else 200
    val names = (1 to 64).map(i => s"g$i").toList
    names.foreach(name => context.track(name))
    intercept[ServerException](publish())
    assert(requests.size == 33)
    val accepted = requests.filter(_.size == 1).flatten.toList
    assert(context.pending() == names.size - accepted.size)
    respond = _ => 200
    publish()
    assert(accepted ++ requests.last == names)
  }
}
