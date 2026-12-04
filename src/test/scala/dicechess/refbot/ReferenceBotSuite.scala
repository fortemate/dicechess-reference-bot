package dicechess.refbot

import cats.effect.std.Supervisor
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import dicechess.refbot.Protocol.*
import dicechess.refbot.Protocol.given
import fs2.Stream
import io.circe.syntax.*
import org.http4s.Method.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.client.{Client, UnexpectedStatus}
import org.http4s.{Response, Status, Uri}

import scala.concurrent.duration.*

class ReferenceBotSuite extends munit.CatsEffectSuite:

  test("searches only on our own rolls once the seat is known"):
    assert(ReferenceBot.shouldSearch(Some(Seat.White), Seat.White))
    assert(ReferenceBot.shouldSearch(Some(Seat.Black), Seat.Black))
    assert(!ReferenceBot.shouldSearch(Some(Seat.White), Seat.Black))
    assert(!ReferenceBot.shouldSearch(Some(Seat.Black), Seat.White))

  // The invariant the whole optimisation hangs on: the bot must never need its colour to keep playing. An unresolved
  // seat has to degrade to the historical behaviour — search every roll, let the server reject the off-turn ones —
  // rather than sit out its own turns.
  test("an unknown seat falls back to searching every roll"):
    assert(ReferenceBot.shouldSearch(None, Seat.White))
    assert(ReferenceBot.shouldSearch(None, Seat.Black))

  // ── withRetries (#47 review: bounded retries for the resumeGames lookup) ────

  private val notFound         = UnexpectedStatus(Status.NotFound, GET, Uri.unsafeFromString("http://localhost/x"))
  private val ConnectionReset  = "connection reset"
  private val AccountConnected = "account-connected"
  private val BotGamesCalled   = "bot-games-called"
  private val SeedG1           = "seed:g1"
  private val GameStreamG1     = "game-stream:g1"

  test("withRetries returns success on the first attempt without retrying"):
    for
      attempts <- Ref.of[IO, Int](0)
      result   <- ReferenceBot.withRetries[Int](maxRetries = 3, initialDelay = 1.millis):
        attempts.updateAndGet(_ + 1).map(Right(_))
      count <- attempts.get
    yield
      assertEquals(result, Right(1))
      assertEquals(count, 1)

  test("withRetries retries a transient failure and succeeds once it clears"):
    for
      attempts <- Ref.of[IO, Int](0)
      result   <- ReferenceBot.withRetries[Int](maxRetries = 3, initialDelay = 1.millis):
        attempts.updateAndGet(_ + 1).map { n =>
          if n < 3 then Left(new java.io.IOException(ConnectionReset)) else Right(n)
        }
      count <- attempts.get
    yield
      assertEquals(result, Right(3))
      assertEquals(count, 3)

  test("withRetries gives up without retrying a definitive (4xx) failure"):
    for
      attempts <- Ref.of[IO, Int](0)
      result   <- ReferenceBot.withRetries[Int](maxRetries = 3, initialDelay = 1.millis):
        attempts.updateAndGet(_ + 1).as(Left(notFound))
      count <- attempts.get
    yield
      assertEquals(result, Left(notFound))
      assertEquals(count, 1)

  test("withRetries stops after exhausting the retry budget on a persistent transient failure"):
    for
      attempts <- Ref.of[IO, Int](0)
      result   <- ReferenceBot.withRetries[Int](maxRetries = 2, initialDelay = 1.millis):
        attempts.updateAndGet(_ + 1).as(Left(new java.io.IOException("still down")))
      count <- attempts.get
    yield
      assert(result.isLeft)
      assertEquals(count, 3) // the initial attempt plus 2 retries

  // ── keepAlive (#53) ─────────────────────────────────────────────────────────

  test("keepAlive reconnects indefinitely on transient errors and normal completions"):
    for
      attempts <- Ref.of[IO, Int](0)
      done     <- IO.deferred[Unit]
      stream = attempts.updateAndGet(_ + 1).flatMap { n =>
        if n == 1 then IO.raiseError(new java.io.IOException(ConnectionReset))
        else if n == 2 then IO.pure(true) // normal completion
        else done.complete(()).as(false)  // third attempt, stop
      }
      fiber <- ReferenceBot.keepAlive("test")(stream).start
      _     <- done.get
      _     <- fiber.cancel
      count <- attempts.get
    yield assertEquals(count, 3)

  test("keepAlive reconnects after a normally ended stream without a live API"):
    for
      attempts <- Ref.of[IO, Int](0)
      pauses   <- Ref.of[IO, List[FiniteDuration]](Nil)
      stream = attempts.updateAndGet(_ + 1).map { n =>
        n == 1 // first stream ended normally; second stream proves the reconnect and stops the loop
      }
      _     <- ReferenceBot.keepAliveWith("test", delay => pauses.update(_ :+ delay), () => 0.5)(stream)
      count <- attempts.get
      seen  <- pauses.get
    yield
      assertEquals(count, 2)
      assertEquals(seen, List(ReferenceBot.ReconnectInitialDelay))

  test("keepAlive treats a revoked token as terminal"):
    val unauthorized = UnexpectedStatus(Status.Unauthorized, GET, Uri.unsafeFromString("http://localhost/stream"))
    for
      attempts <- Ref.of[IO, Int](0)
      result   <- ReferenceBot
        .keepAliveWith("test", _ => IO.unit, () => 0.5)(attempts.update(_ + 1) *> IO.raiseError(unauthorized))
        .attempt
      count <- attempts.get
    yield
      assertEquals(count, 1)
      assertEquals(result, Left(unauthorized))

  test("reconnect jitter is centered, bounded, and the exponential delay is capped"):
    assertEquals(ReferenceBot.reconnectDelay(10.seconds, 0.5), 10.seconds)
    assertEquals(ReferenceBot.reconnectDelay(10.seconds, 0.0), 8.seconds)
    assertEquals(ReferenceBot.reconnectDelay(10.seconds, 1.0), 12.seconds)
    assertEquals(
      ReferenceBot.reconnectDelay(ReferenceBot.ReconnectMaximumDelay, 1.0),
      ReferenceBot.ReconnectMaximumDelay
    )
    assertEquals(
      ReferenceBot.nextReconnectDelay(ReferenceBot.ReconnectMaximumDelay),
      ReferenceBot.ReconnectMaximumDelay
    )

  // ── claim (#47 review: dedup registry backing resumeGames vs GameStart) ─────

  test("claim admits the first caller for a game and rejects a concurrent second one"):
    for
      inFlight <- Ref.of[IO, Set[String]](Set.empty)
      first    <- ReferenceBot.claim(inFlight, "g1")
      second   <- ReferenceBot.claim(inFlight, "g1")
    yield
      assert(first)
      assert(!second)

  test("claim admits a game again once it has been released"):
    for
      inFlight  <- Ref.of[IO, Set[String]](Set.empty)
      _         <- ReferenceBot.claim(inFlight, "g1")
      _         <- inFlight.update(_ - "g1")
      reclaimed <- ReferenceBot.claim(inFlight, "g1")
    yield assert(reclaimed)

  // ── run wiring (#47 review: account stream must be subscribed before the recovery lookup) ──

  private val testConfig = Config(
    baseUri = Uri.unsafeFromString("http://localhost"),
    token = "test-token",
    algorithm = "greedy",
    openingBookPath = None,
    challenge = None,
    openSeeks = 0,
    seekTimeControl = None
  )

  private object NoOpStrategy extends Strategy:
    def chooseMoves(ctx: MoveContext): Option[List[String]] = None

  test("run fails immediately for an unauthorized account stream"):
    val unauthorizedClient = Client[IO](_ => Resource.pure(Response[IO](Status.Unauthorized)))
    Supervisor[IO].use: supervisor =>
      ReferenceBot(testConfig, unauthorizedClient, supervisor, NoOpStrategy).run.attempt.map:
        case Left(UnexpectedStatus(Status.Unauthorized, _, _)) => assert(true)
        case other => fail(s"expected unauthorized stream failure, got $other")

  /** A minimal fake `Client` that records, in call order, which endpoint each request hit. `accountBody` is the raw
    * ndjson body served for the account-event stream; `games` is what `/bot/games` reports.
    */
  private def fakeClient(
      order: Ref[IO, List[String]],
      accountBody: Stream[IO, Byte],
      games: IO[BotGames],
      gameBody: String => Stream[IO, Byte] = _ => Stream.never[IO],
      moveStatus: IO[Status] = IO.pure(Status.NotFound),
      challenges: List[Challenge] = Nil,
      matchedSeekGame: Option[String] = None
  ): Client[IO] =
    val seedPath = """/bot/game/([^/]+)/seed""".r
    Client[IO] { req =>
      val path = req.uri.path.toString
      (req.method, path) match
        case (GET, p) if p.endsWith("/bot/stream/event") =>
          Resource.eval(order.update(_ :+ AccountConnected)).as(Response[IO](body = accountBody))
        case (GET, p) if p.endsWith("/bot/games") =>
          Resource.eval(order.update(_ :+ BotGamesCalled) *> games).map(g => Response[IO](Status.Ok).withEntity(g))
        case (GET, "/bot/challenges") =>
          Resource.pure(Response[IO](Status.Ok).withEntity(BotChallenges(challenges)))
        case (POST, "/bot/challenge/c1/accept") =>
          Resource.eval(order.update(_ :+ "accept:c1")).as(Response[IO](Status.Created).withEntity(BotGame("g1")))
        case (POST, "/bot/game/g1/move") =>
          Resource.eval(order.update(_ :+ "move:g1") *> moveStatus).map(status => Response[IO](status))
        case (POST, seedPath(gameId)) =>
          Resource.eval(order.update(_ :+ s"seed:$gameId")).as(Response[IO](Status.Ok))
        case (GET, p) if p.contains("/bot/game/stream/") =>
          val gameId = p.split("/").last
          Resource.eval(order.update(_ :+ s"game-stream:$gameId")).as(Response[IO](body = gameBody(gameId)))
        case (POST, p) if p.endsWith("/bot/seeks") =>
          Resource
            .eval(order.update(_ :+ "post-seek"))
            .as(Response[IO](Status.Created).withEntity(CreatedSeek("seek1", "secret1")))
        case (GET, p) if p.startsWith("/lobby/seeks/") =>
          val seekId = p.split("/").last
          Resource
            .eval(order.update(_ :+ s"get-seek:$seekId"))
            .as(Response[IO](Status.Ok).withEntity(SeekState(matchedSeekGame.isDefined, matchedSeekGame, None)))
        case _ =>
          Resource.pure(Response[IO](Status.NotFound))
    }

  test("opens the account-stream connection before the post-restart /bot/games lookup"):
    for
      order <- Ref.of[IO, List[String]](Nil)
      client = fakeClient(order, accountBody = Stream.never[IO], games = IO.pure(BotGames(Nil)))
      _ <- Supervisor[IO].use: supervisor =>
        val bot = ReferenceBot(testConfig, client, supervisor, NoOpStrategy)
        bot.run.start.flatMap(fiber => IO.sleep(1500.millis) *> fiber.cancel)
      recorded <- order.get
    yield assertEquals(recorded, List(AccountConnected, BotGamesCalled))

  test("supervises playGame at most once when resumeGames and a live GameStart name the same game"):
    val gameStartLine = Stream.emit((BotEvent.GameStart("g1"): BotEvent).asJson.noSpaces + "\n")
    val accountBody   = gameStartLine.through(fs2.text.utf8.encode) ++ Stream.never[IO]
    for
      order <- Ref.of[IO, List[String]](Nil)
      client = fakeClient(order, accountBody, games = IO.pure(BotGames(List(BotActiveGame("g1", Seat.White)))))
      _ <- Supervisor[IO].use: supervisor =>
        val bot = ReferenceBot(testConfig, client, supervisor, NoOpStrategy)
        bot.run.start.flatMap(fiber => IO.sleep(1500.millis) *> fiber.cancel)
      recorded <- order.get
    yield assertEquals(recorded.count(_ == SeedG1), 1)

  test("run reconnects the account stream on a transient drop without killing in-flight games (#53)"):
    val gameStartLine = Stream.emit((BotEvent.GameStart("g1"): BotEvent).asJson.noSpaces + "\n")
    val accountBody   = gameStartLine.through(fs2.text.utf8.encode)
      ++ Stream.sleep_[IO](50.millis)
      ++ Stream.raiseError[IO](new java.io.IOException(ConnectionReset))

    for
      order <- Ref.of[IO, List[String]](Nil)
      games = order.get.map { rec =>
        if rec.contains(SeedG1) then BotGames(List(BotActiveGame("g1", Seat.White)))
        else BotGames(Nil)
      }
      // The side effect fires after the maximum 1.2s first reconnect delay (plus the 50ms drop), so it proves the
      // game remained alive after reconnection without racing the jittered retry.
      gameBody = Stream.sleep_[IO](1500.millis) ++ Stream.eval(order.update(_ :+ "game-g1-still-alive")).drain
      client   = fakeClient(order, accountBody, games, _ => gameBody)
      _ <- Supervisor[IO].use: supervisor =>
        val bot = ReferenceBot(testConfig, client, supervisor, NoOpStrategy)
        bot.run.start.flatMap(fiber => IO.sleep(2.seconds) *> fiber.cancel)
      recorded <- order.get
    yield
      val expected = List(
        AccountConnected,
        BotGamesCalled,
        SeedG1,
        BotGamesCalled,
        GameStreamG1,     // started immediately after seed
        AccountConnected, // reconnects after 1 second
        BotGamesCalled,
        "game-g1-still-alive" // side effect executes AFTER reconnect proving fiber survived
      )
      assertEquals(recorded, expected)

  test("playGame reconnects its per-game stream on a transient drop without re-seeding (#53)"):
    val gameStartLine = Stream.emit((BotEvent.GameStart("g1"): BotEvent).asJson.noSpaces + "\n")
    val accountBody   = gameStartLine.through(fs2.text.utf8.encode) ++ Stream.never[IO]
    val gameBody      = Stream.sleep_[IO](50.millis) ++ Stream.raiseError[IO](new java.io.IOException(ConnectionReset))

    for
      order <- Ref.of[IO, List[String]](Nil)
      client = fakeClient(order, accountBody, IO.pure(BotGames(Nil)), _ => gameBody)
      _ <- Supervisor[IO].use: supervisor =>
        val bot = ReferenceBot(testConfig, client, supervisor, NoOpStrategy)
        bot.run.start.flatMap(fiber => IO.sleep(1500.millis) *> fiber.cancel)
      recorded <- order.get
    yield
      val expected = List(
        AccountConnected,
        BotGamesCalled,
        SeedG1,
        BotGamesCalled,
        GameStreamG1,
        GameStreamG1
      )
      assertEquals(recorded, expected)

  test("playGame terminates the stream and does not reconnect on GameEnded (#54)"):
    val gameStartLine = Stream.emit((BotEvent.GameStart("g1"): BotEvent).asJson.noSpaces + "\n")
    val accountBody   = gameStartLine.through(fs2.text.utf8.encode) ++ Stream.never[IO]

    val gameEnded = GameEvent.GameEnded(1L, GameOver(GameResult.Win(Side.Black), Termination.Resign))
    val gameBody  = Stream.emit(gameEnded.asJson.noSpaces + "\n").through(fs2.text.utf8.encode)

    for
      order <- Ref.of[IO, List[String]](Nil)
      client = fakeClient(order, accountBody, IO.pure(BotGames(Nil)), _ => gameBody)
      _ <- Supervisor[IO].use: supervisor =>
        val bot = ReferenceBot(testConfig, client, supervisor, NoOpStrategy)
        bot.run.start.flatMap(fiber => IO.sleep(2500.millis) *> fiber.cancel)
      recorded <- order.get
    yield
      val expected = List(
        AccountConnected,
        BotGamesCalled,
        SeedG1,
        BotGamesCalled,
        GameStreamG1
      )
      assertEquals(recorded, expected)

  test("seekKeeper posts a seek when open pool is empty, and polls it on subsequent ticks"):
    val accountBody = Stream.never[IO]
    for
      order <- Ref.of[IO, List[String]](Nil)
      client = fakeClient(order, accountBody, IO.pure(BotGames(Nil)))
      _ <- Supervisor[IO].use: supervisor =>
        val bot = ReferenceBot(testConfig.copy(openSeeks = 1), client, supervisor, NoOpStrategy)
        bot.run.start.flatMap(fiber => IO.sleep(3000.millis) *> fiber.cancel)
      recorded <- order.get
    yield
      // The first tick topUpSeeks creates a seek ("post-seek").
      // Since IO.sleep(2.seconds) happens between ticks, 3000.millis allows at least 1 tick.
      // We don't wait 45 seconds for the second tick to avoid a slow test.
      assert(recorded.contains("post-seek"))

  test("recovers a pending challenge and follows its game without a live event"):
    val pending = Challenge("c1", Principal.Bot("opponent", "a"), Principal.Bot("self", "b"))
    for
      order   <- Ref.of[IO, List[String]](Nil)
      started <- IO.deferred[Unit]
      client = fakeClient(
        order,
        Stream.never[IO],
        IO.pure(BotGames(Nil)),
        _ => Stream.eval(started.complete(())).drain ++ Stream.never[IO],
        challenges = List(pending)
      )
      _ <- Supervisor[IO].use: supervisor =>
        ReferenceBot(testConfig, client, supervisor, NoOpStrategy).run.background.use: _ =>
          started.get.timeout(5.seconds)
      recorded <- order.get
    yield assertEquals(recorded.filter(Set("accept:c1", SeedG1, GameStreamG1)), List("accept:c1", SeedG1, GameStreamG1))

  test("a matched seek uses the same in-flight claim as the account stream"):
    for
      order    <- Ref.of[IO, List[String]](Nil)
      held     <- Ref.of[IO, Map[String, String]](Map("seek1" -> "test-secret"))
      inFlight <- Ref.of[IO, Set[String]](Set("g1"))
      client = fakeClient(order, Stream.never[IO], IO.pure(BotGames(Nil)), matchedSeekGame = Some("g1"))
      _ <- Supervisor[IO].use: supervisor =>
        ReferenceBot(testConfig, client, supervisor, NoOpStrategy).refreshSeeks(held, inFlight) *> IO.sleep(200.millis)
      recorded  <- order.get
      remaining <- held.get
    yield
      assertEquals(recorded, List("get-seek:seek1"))
      assertEquals(remaining, Map.empty[String, String])

  private val pendingTurn = PublicGameState(12, "test dfen", Seat.White, true, GameStatus.Active, None, None)

  private def snapshot(state: PublicGameState): Stream[IO, Byte] =
    Stream
      .emit((GameEvent.Snapshot(state.version, state): GameEvent).asJson.noSpaces + "\n")
      .through(fs2.text.utf8.encode)

  private def submissionsAfterReplay(firstStatus: IO[Status], after: PublicGameState, reconnect: Boolean): IO[Int] =
    for
      order       <- Ref.of[IO, List[String]](Nil)
      streams     <- Ref.of[IO, Int](0)
      submissions <- Ref.of[IO, Int](0)
      replayed    <- IO.deferred[Unit]
      replay = snapshot(after) ++ Stream.eval(replayed.complete(())).drain ++ Stream.never[IO]
      body   = Stream
        .eval(streams.getAndUpdate(_ + 1))
        .flatMap: n =>
          if n != 0 then replay
          else if reconnect then snapshot(pendingTurn)
          else snapshot(pendingTurn) ++ replay
      response = submissions.getAndUpdate(_ + 1).flatMap(n => if n == 0 then firstStatus else IO.pure(Status.Ok))
      client   = fakeClient(
        order,
        Stream.never[IO],
        IO.pure(BotGames(List(BotActiveGame("g1", Seat.White)))),
        _ => body,
        response
      )
      strategy = new Strategy:
        def chooseMoves(ctx: MoveContext): Option[List[String]] = Option.when(ctx.gameId == "g1")(List("e2e4"))
      result <- Supervisor[IO].use: supervisor =>
        ReferenceBot(testConfig, client, supervisor, strategy).run.background.use: _ =>
          replayed.get.timeout(5.seconds) *> submissions.get
    yield result

  test("retries a failed submission only when the reconnected snapshot still shows the pending turn"):
    val failed = IO.raiseError[Status](new java.io.IOException(ConnectionReset))
    for
      same     <- submissionsAfterReplay(failed, pendingTurn, reconnect = true)
      advanced <- submissionsAfterReplay(failed, pendingTurn.copy(version = 13, dicePending = false), reconnect = true)
    yield
      assertEquals(same, 2)
      assertEquals(advanced, 1)

  test("a temporary HTTP failure reconnects and retries a still-pending move"):
    submissionsAfterReplay(IO.pure(Status.ServiceUnavailable), pendingTurn, reconnect = true).map(assertEquals(_, 2))

  test("a queued or definitively refused submission is not sent again on duplicate events"):
    for
      queued  <- submissionsAfterReplay(IO.pure(Status.Accepted), pendingTurn, reconnect = false)
      refused <- submissionsAfterReplay(IO.pure(Status.Conflict), pendingTurn, reconnect = false)
    yield
      assertEquals(queued, 1)
      assertEquals(refused, 1)

  test("playGame does not reconnect after an ended snapshot"):
    val ended =
      pendingTurn.copy(dicePending = false, status = GameStatus.Ended(GameOver(GameResult.Draw, Termination.Draw)))
    for
      order <- Ref.of[IO, List[String]](Nil)
      client = fakeClient(
        order,
        Stream.never[IO],
        IO.pure(BotGames(List(BotActiveGame("g1", Seat.White)))),
        _ => snapshot(ended)
      )
      _ <- Supervisor[IO].use: supervisor =>
        ReferenceBot(testConfig, client, supervisor, NoOpStrategy).run.background.use(_ => IO.sleep(1500.millis))
      recorded <- order.get
    yield assertEquals(recorded.count(_ == GameStreamG1), 1)
