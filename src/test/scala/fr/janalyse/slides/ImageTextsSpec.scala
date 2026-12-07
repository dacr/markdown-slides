package fr.janalyse.slides

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import fr.janalyse.slides.core.DeckParser
import fr.janalyse.slides.model.*
import fr.janalyse.slides.search.{Embeddings, ImageTexts, VisionUnavailable}
import fr.janalyse.slides.security.PinLimits
import fr.janalyse.slides.store.Store
import zio.*
import zio.test.*

import java.awt.image.BufferedImage
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

object ImageTextsSpec extends ZIOSpecDefault {

  private val root = Path.of("/slides").normalize()

  /** A stub vision server answering `answer`, or `status` with an error, counting the requests. */
  private def visionServer(answer: String, status: Int = 200) =
    ZIO.acquireRelease(ZIO.attemptBlocking {
      val requests = new AtomicInteger(0)
      val server   = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.createContext(
        "/v1/chat/completions",
        (exchange: HttpExchange) => {
          exchange.getRequestBody.readAllBytes()
          requests.incrementAndGet()
          val json  = answer.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
          val body  = (if (status == 200) s"""{"choices":[{"message":{"role":"assistant","content":"$json"}}]}""" else """{"error":{"message":"overloaded"}}""").getBytes(StandardCharsets.UTF_8)
          exchange.sendResponseHeaders(status, body.length.toLong)
          exchange.getResponseBody.write(body)
          exchange.close()
        }
      )
      server.start()
      (s"http://127.0.0.1:${server.getAddress.getPort}", requests, server)
    })((_, _, server) => ZIO.succeed(server.stop(0)))

  private def config(data: Path, visionUrl: String) =
    AppConfig(
      listen = ListenConfig("127.0.0.1", 0),
      dataDirectory = data.toString,
      sources = "",
      excludes = "",
      scanIntervalSeconds = 2,
      themeDirectories = "",
      defaultTheme = "orange-white",
      slideWidth = 960,
      slideHeight = 700,
      browser = "",
      pdfAuthor = "",
      pin = PinLimits(),
      embeddings = EmbeddingsConfig("", "", "", "", "", 60, 16),
      vision = VisionConfig(visionUrl, "vision-model", "", "", "", 30, 800)
    )

  private def picture(file: Path, color: Int): Unit = {
    Files.createDirectories(file.getParent)
    val image = new BufferedImage(1200, 300, BufferedImage.TYPE_INT_ARGB)
    val g     = image.createGraphics()
    g.setColor(new java.awt.Color(color))
    g.fillRect(100, 100, 500, 100)
    g.dispose()
    ImageIO.write(image, "png", file.toFile)
  }

  private def temporaryDirectory = ZIO.acquireRelease(ZIO.attemptBlocking(Files.createTempDirectory("slides-images")))(dir =>
    ZIO.attemptBlocking(Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))).orDie
  )

  def spec = suite("Text of the pictures")(
    test("a picture is found within the source only, relative to its deck directory or to the source root") {
      assertTrue(
        ImageTexts.resolve(root, "2024-talk", "images/flow.png").contains(root.resolve("2024-talk/images/flow.png")),
        ImageTexts.resolve(root, "2024-talk", "./images/flow.PNG?v=2#top").contains(root.resolve("2024-talk/images/flow.PNG")),
        ImageTexts.resolve(root, "2024-talk", "images/with%20space.jpg").contains(root.resolve("2024-talk/images/with space.jpg")),
        ImageTexts.resolve(root, "2024-talk", "/shared/logo.gif").contains(root.resolve("shared/logo.gif")),
        ImageTexts.resolve(root, "2024-talk", "../other-talk/schema.png").contains(root.resolve("other-talk/schema.png")),
        ImageTexts.resolve(root, "2024-talk", "../../etc/secret.png").isEmpty,
        ImageTexts.resolve(root, "2024-talk", "https://example.org/remote.png").isEmpty,
        ImageTexts.resolve(root, "2024-talk", "data:image/png;base64,AAAA").isEmpty,
        ImageTexts.resolve(root, "2024-talk", "images/diagram.svg").isEmpty
      )
    },
    test("the model answer is kept without its reasoning, code fences and \"no text\" sentences") {
      assertTrue(
        ImageTexts.clean("<think>let me look</think>\n```text\nKafka cluster\n  Broker 1\n```") == "Kafka cluster\n  Broker 1",
        ImageTexts.clean("There is no readable text in this image.") == "",
        ImageTexts.clean("Aucun texte n’est lisible sur l’image.") == "",
        ImageTexts.clean("N/A") == "",
        ImageTexts.clean("Producer\n\n\n\nConsumer") == "Producer\n\nConsumer"
      )
    },
    test("the pictures of a deck are read once, whatever the slides and the decks showing them, and kept by content") {
      ZIO.scoped {
        for {
          dir                     <- temporaryDirectory
          source                   = dir.resolve("slides")
          _                       <- ZIO.attemptBlocking {
                                       picture(source.resolve("talk/images/flow.png"), 0xff0000)
                                       picture(source.resolve("talk/images/same-content.png"), 0xff0000) // same content : read once
                                       picture(source.resolve("talk/images/other.png"), 0x0000ff)
                                       Files.writeString(source.resolve("talk/images/broken.png"), "not a picture")
                                     }
          (url, requests, _)      <- visionServer("Producer → Topic → Consumer")
          appConfig                = config(dir.resolve("data"), url)
          store                   <- Store.layer.build.provideSome[Scope](ZLayer.succeed(appConfig)).map(_.get)
          available               <- Ref.make(Option.empty[Boolean])
          texts                    = ImageTexts(appConfig, store, available)
          markdown                 =
            "# Talk\n\n![](images/flow.png)\n\n---\n\n![](images/same-content.png) ![](images/other.png) ![](images/broken.png) ![](https://x.org/a.png)\n\n---\n\nno picture\n"
          parsed                   = DeckParser.parse(markdown, "index.md")
          now                      = Instant.EPOCH
          deck                     = Deck("slides:talk/index.md", "slides", "talk/index.md", "talk", "index.md", parsed.title, "", None, Map.empty, 3, 3, "h1", 0, now, discoveredAt = now, changedAt = now)
          content                  = DeckContent(deck.id, "h1", markdown, parsed.slides)
          first                   <- texts.readDeck(source, deck, content)
          afterFirst               = requests.get()
          again                   <- texts.readDeck(source, deck, content)
          changed                 <- texts.readDeck(source, deck, content.copy(contentHash = "h2"))
        } yield assertTrue(
          afterFirst == 2, // flow.png and other.png : same-content.png has the content of flow.png, broken.png can't be decoded
          requests.get() == 2,
          first.byPosition == Map((0, 0) -> "Producer → Topic → Consumer", (1, 0) -> "Producer → Topic → Consumer"),
          again.key == first.key,
          changed.key != first.key
        )
      }
    },
    test("an unavailable vision server keeps nothing : the deck is tried again later") {
      ZIO.scoped {
        for {
          dir                <- temporaryDirectory
          source              = dir.resolve("slides")
          _                  <- ZIO.attemptBlocking(picture(source.resolve("talk/flow.png"), 0x00ff00))
          (url, requests, _) <- visionServer("", status = 503)
          appConfig           = config(dir.resolve("data"), url)
          store              <- Store.layer.build.provideSome[Scope](ZLayer.succeed(appConfig)).map(_.get)
          availability       <- Ref.make(Option.empty[Boolean])
          texts               = ImageTexts(appConfig, store, availability)
          parsed              = DeckParser.parse("![](flow.png)", "index.md")
          now                 = Instant.EPOCH
          deck                = Deck("slides:talk/index.md", "slides", "talk/index.md", "talk", "index.md", "t", "", None, Map.empty, 1, 1, "h", 0, now, discoveredAt = now, changedAt = now)
          result             <- texts.readDeck(source, deck, DeckContent(deck.id, "h", "", parsed.slides)).exit
          kept               <- store.imageTextCount
          available          <- texts.isAvailable
        } yield assertTrue(
          result.causeOption.flatMap(_.failureOption).exists(_.isInstanceOf[VisionUnavailable]),
          kept == 0L,
          available.contains(false),
          requests.get() == 1
        )
      }
    },
    test("the text read in the pictures is embedded with the slide") {
      val now   = Instant.EPOCH
      val deck  = Deck("d", "s", "p", "", "f", "Kafka", "", None, Map.empty, 1, 1, "h", 0, now, discoveredAt = now, changedAt = now)
      val slide = Slide(0, 0, "", "say it", "", "Flow", "the flow")
      assertTrue(Embeddings.slideText(deck, slide, "Producer → Topic") == "Kafka › Flow\nthe flow\nProducer → Topic\nsay it")
    }
  )
}
