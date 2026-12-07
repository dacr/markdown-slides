package fr.janalyse.slides.search

import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import fr.janalyse.slides.AppConfig
import fr.janalyse.slides.model.*
import fr.janalyse.slides.store.Store
import zio.*

import java.awt.image.BufferedImage
import java.awt.{Color, RenderingHints}
import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path}
import java.time.Duration as JDuration
import java.util.Base64
import javax.imageio.{IIOImage, ImageIO, ImageWriteParam}

// OpenAI compatible /v1/chat/completions wire types, only the fields used
private case class VisionImageUrl(url: String)
private case class VisionPart(`type`: String, text: Option[String] = None, image_url: Option[VisionImageUrl] = None)
private case class VisionMessage(role: String, content: List[VisionPart])
private case class VisionRequest(model: String, messages: List[VisionMessage], temperature: Double, max_tokens: Int, repeat_penalty: Double, stream: Boolean = false)
private case class VisionAnswer(content: Option[String] = None)
private case class VisionChoice(message: VisionAnswer = VisionAnswer())
private case class VisionError(message: String = "")
private case class VisionResponse(choices: List[VisionChoice] = Nil, error: Option[VisionError] = None)

private object VisionCodecs {
  given JsonValueCodec[VisionRequest]  = JsonCodecMaker.make
  given JsonValueCodec[VisionResponse] = JsonCodecMaker.make
}

/** The vision server can't be used now (unreachable, overloaded, failing) : the deck is tried again later. */
case class VisionUnavailable(message: String) extends Exception(message)

/** The text of the pictures of the slides : a vision model transcribes what each picture shows written (diagrams, screenshots, schemas), for the search by words and by
  * meaning. Each picture is read once, kept by the SHA-256 of its content whatever the decks showing it ; reading it again only happens with another model or prompt.
  *
  * Only the local pictures of the sources are read (png, jpeg, gif, bmp) : the remote ones and the svg are left out.
  */
class ImageTexts(config: AppConfig, store: Store, available: Ref[Option[Boolean]]) {

  import VisionCodecs.given

  private val settings = config.vision
  private val client   = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(JDuration.ofSeconds(10)).build()

  def enabled: Boolean = settings.enabled

  def model: String = settings.model

  /** None : not tried yet. */
  def isAvailable: UIO[Option[Boolean]] = available.get

  /** What a picture text is read with : another model, prompt or picture size reads the pictures again. */
  val key: String = s"$model:${ImageTexts.PromptVersion}:${settings.maxImageSize}"

  // ==================================================================================================================
  // Vision server

  /** The picture as a JPEG for the model : transparency on white, scaled down to the configured size. */
  private def prepare(bytes: Array[Byte]): Option[Array[Byte]] =
    Option(ImageIO.read(new ByteArrayInputStream(bytes))).filter(image => image.getWidth > 0 && image.getHeight > 0).map { image =>
      val scale  = math.min(1.0, settings.maxImageSize.max(64).toDouble / math.max(image.getWidth, image.getHeight))
      val width  = math.max(1, math.round(image.getWidth * scale).toInt)
      val height = math.max(1, math.round(image.getHeight * scale).toInt)
      val rgb    = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
      val g      = rgb.createGraphics()
      try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.setColor(Color.WHITE)
        g.fillRect(0, 0, width, height)
        g.drawImage(image, 0, 0, width, height, null)
      } finally g.dispose()
      val out    = new ByteArrayOutputStream()
      val writer = ImageIO.getImageWritersByFormatName("jpg").next()
      val param  = writer.getDefaultWriteParam
      param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT)
      param.setCompressionQuality(0.9f)
      val stream = ImageIO.createImageOutputStream(out)
      try {
        writer.setOutput(stream)
        writer.write(null, new IIOImage(rgb, null, null), param)
      } finally {
        stream.close()
        writer.dispose()
      }
      out.toByteArray
    }

  /** The text the model reads in the picture, "" when it shows none. */
  private def ask(jpeg: Array[Byte]): Task[String] =
    ZIO.suspend {
      val payload = VisionRequest(
        model = model,
        messages = List(
          VisionMessage(
            "user",
            List(
              VisionPart("image_url", image_url = Some(VisionImageUrl(s"data:image/jpeg;base64,${Base64.getEncoder.encodeToString(jpeg)}"))),
              VisionPart("text", text = Some(ImageTexts.Prompt))
            )
          )
        ),
        temperature = 0.0,
        max_tokens = 1500,
        repeat_penalty = 1.05
      )
      val builder = HttpRequest
        .newBuilder(URI.create(settings.baseUrl.stripSuffix("/") + "/v1/chat/completions"))
        .timeout(JDuration.ofSeconds(settings.timeoutSeconds.max(10).toLong))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(writeToArray(payload)))
      settings.authorization.foreach(builder.header("Authorization", _))
      for {
        response <- ZIO
                      .fromCompletableFuture(client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofByteArray()))
                      .mapError(err => VisionUnavailable(s"Vision server ${settings.baseUrl} unreachable : ${err.getMessage}"))
        status    = response.statusCode()
        body      = new String(response.body(), java.nio.charset.StandardCharsets.UTF_8)
        _        <- ZIO.when(status >= 500 || status == 429 || status == 408)(ZIO.fail(VisionUnavailable(s"Vision server answered $status : ${body.take(300)}")))
        _        <- ZIO.when(status / 100 != 2)(ZIO.fail(new RuntimeException(s"Vision server answered $status : ${body.take(300)}")))
        parsed   <- ZIO.attempt(readFromString[VisionResponse](body))
        _        <- ZIO.foreachDiscard(parsed.error)(err => ZIO.fail(VisionUnavailable(s"Vision server error : ${err.message}")))
      } yield ImageTexts.clean(parsed.choices.headOption.flatMap(_.message.content).getOrElse(""))
    }.tapBoth(
      {
        case _: VisionUnavailable => available.set(Some(false))
        case _                    => ZIO.unit
      },
      _ => available.set(Some(true))
    )

  // ==================================================================================================================
  // Pictures

  /** The text of a picture file and the SHA-256 of its content : known already, else read by the model and kept. A picture the model can't take (not decodable,
    * refused) is kept with no text, not to be tried again.
    */
  def textOf(file: Path): Task[(String, String)] =
    for {
      bytes  <- ZIO.attemptBlocking(Files.readAllBytes(file))
      hash    = Embeddings.digest(bytes)
      cached <- store.imageText(hash)
      text   <- cached.filter(_.key == key) match {
                  case Some(known) => ZIO.succeed(known.text)
                  case None        =>
                    for {
                      jpeg   <- ZIO.attemptBlocking(prepare(bytes)).catchAll(_ => ZIO.none)
                      read   <- jpeg match {
                                  case None        => ZIO.logWarning(s"Picture $file can't be decoded, its text is not read").as("")
                                  case Some(image) =>
                                    ask(image).catchSome { case err if !err.isInstanceOf[VisionUnavailable] =>
                                      ZIO.logWarning(s"Picture $file refused by the vision model : ${err.getMessage}").as("")
                                    }
                                }
                      now    <- Clock.instant
                      _      <- store.saveImageText(ImageText(hash, key, read, now))
                      _      <- ZIO.logInfo(s"Text read in $file : ${read.length} characters")
                    } yield read
                }
    } yield (hash, text)

  /** The text read in the pictures of a deck, by slide, reading those not read yet ; and the key (Deck.imageTextKey) telling what it comes from. */
  def readDeck(root: Path, deck: Deck, content: DeckContent): Task[DeckImageTexts] =
    for {
      read <- ZIO.foreach(content.slides.filter(_.images.nonEmpty)) { slide =>
                for {
                  files <- ZIO.attemptBlocking(slide.images.flatMap(ImageTexts.resolve(root, deck.directory, _)).distinct.filter(Files.isRegularFile(_)))
                  texts <- ZIO.foreach(files)(textOf)
                } yield (slide, texts)
              }
      hashes = read.flatMap((slide, texts) => texts.map((hash, _) => s"${slide.h}/${slide.v}/$hash"))
      slides = read.flatMap { (slide, texts) =>
                 val text = texts.map(_._2.trim).filter(_.nonEmpty).distinct.mkString("\n\n")
                 Option.when(text.nonEmpty)(SlideImageText(slide.h, slide.v, text))
               }
    } yield DeckImageTexts(deck.id, content.contentHash, Embeddings.digest((key :: content.contentHash :: hashes).mkString("\n")).take(16), slides)

  def count: Task[Long] = store.imageTextCount
}

object ImageTexts {

  /** Bumped when the prompt changes : the pictures are read again. */
  val PromptVersion = "1"

  val Prompt: String =
    """Transcribe all the text readable in this image, verbatim, in its original language, in reading order, one line per line of text : titles, labels of diagrams and
      |schemas, text of screenshots, code, tables, captions, logos. Do not describe the image, do not translate, do not comment, do not add anything. If the image shows no
      |readable text, answer with an empty message.""".stripMargin.replace("\n", " ")

  /** The pictures read : the formats the vision models and the JVM both take. */
  val Readable: Set[String] = Set("png", "jpg", "jpeg", "gif", "bmp")

  /** The local picture a slide reference names, within its source : relative to the deck directory, or to the source root when it starts with `/`. Remote pictures, data
    * urls, other formats and paths leaving the source give None.
    */
  def resolve(root: Path, directory: String, reference: String): Option[Path] = {
    val raw = reference.trim
    if (raw.isEmpty || raw.contains("://") || raw.startsWith("//") || raw.toLowerCase.startsWith("data:")) None
    else {
      val path    = raw.takeWhile(c => c != '?' && c != '#')
      val decoded = scala.util.Try(java.net.URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")).getOrElse(path)
      val ext     = decoded.split('.').lastOption.map(_.toLowerCase).getOrElse("")
      val base    = if (decoded.startsWith("/")) root else root.resolve(directory)
      val file    = scala.util.Try(base.resolve(decoded.stripPrefix("/")).normalize()).toOption
      file.filter(f => Readable.contains(ext) && f.startsWith(root.normalize()))
    }
  }

  private val ThinkBlock   = """(?s)<think>.*?</think>""".r
  private val Fence        = """^\s*(`{3,}|~{3,})\w*\s*$""".r
  private val NoTextLine   =
    """(?i)^\W*(?:(?:there is |there's |the image (?:shows|contains|has) )?no (?:readable |visible )?text.*|(?:the image )?(?:does not|doesn't) (?:contain|show) (?:any )?(?:readable |visible )?text.*|aucune? (?:texte|inscription).*|il n['’]y a (?:pas de|aucune?) (?:texte|inscription).*|pas de texte.*|none|n/?a|empty|\(?empty message\)?|vide)\W*$""".r

  /** The model answer as kept : its reasoning, code fences and "no text" sentences removed, the blank lines collapsed. */
  def clean(answer: String): String =
    ThinkBlock
      .replaceAllIn(answer, "")
      .replace("\r", "")
      .split("\n", -1)
      .map(_.stripTrailing)
      .filterNot(line => Fence.matches(line) || NoTextLine.matches(line.trim))
      .mkString("\n")
      .replaceAll("""\n{3,}""", "\n\n")
      .trim
      .take(4000)

  val layer: ZLayer[AppConfig & Store, Nothing, ImageTexts] =
    ZLayer.fromZIO(for {
      config    <- ZIO.service[AppConfig]
      store     <- ZIO.service[Store]
      available <- Ref.make(Option.empty[Boolean])
    } yield ImageTexts(config, store, available))
}
