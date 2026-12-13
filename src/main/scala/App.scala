import Channel.AdminPhone
import cask.model.Response
import io.circe.Decoder
import io.circe.parser.decode
import sttp.client4.ResponseException.UnexpectedStatusCode
import sttp.model.HeaderNames.{ ContentType, Location }
import views.Home

import scala.annotation.unused

object App extends cask.MainRoutes:
  override def port: Int = Env.get("PORT", "8080").toInt
  override def host: String = "0.0.0.0"

  private val lichessTeam =
    "Lichess team" // must match https://github.com/lichess-org/lila/blob/93488dc9894d455162a3278a66bf693631686c20/modules/core/src/main/perm.scala#L109
  private val requiredScopes = Seq("web:mod")
  private val homePage = Home.render(Env.get("VERSION", ""), lichessTeam, requiredScopes)

  @cask.staticResources("/static")
  def staticEndpoint(): String = "."

  @cask.get("/")
  def home() = homePage

  @cask.get("/login")
  def login(): Response[String] =
    val codeVerifier = Pkce.generateCodeVerifier()

    cask.Response(
      "",
      headers = Seq(Location -> Lichess.requestAuthorizationCode(codeVerifier, requiredScopes).toString),
      statusCode = 302,
      cookies = Seq(
        cask.Cookie(
          name = "codeVerifier",
          value = codeVerifier,
          path = "/",
          httpOnly = true
        )
      )
    )

  @cask.get("/callback")
  def callback(
      codeVerifier: cask.Cookie,
      code: Option[String] = None,
      error_description: Option[String] = None,
      @unused state: Option[String] = None,
      @unused error: Option[String] = None
  ): Response[String] =
    (error_description, code) match
      case (Some(desc), _) =>
        scribe.error(s"Error during authentication: $desc")
        cask.Response(s"Error during authentication: $desc", statusCode = 400)
      case (_, None) =>
        scribe.error("Missing authorization code.")
        cask.Response("Missing authorization code.", statusCode = 400)
      case (_, Some(code)) =>
        val res = for
          token <- Lichess
            .obtainAccessToken(code, codeVerifier.value)
            .body
            .map(_.access_token)
            .left
            .map(e => s"Failed to obtain access token: ${e.getMessage}")
          me <- Lichess.me(token).body.left.map(e => s"Failed to fetch account: ${e.getMessage}")
          account <- Lichess.me(token, Map("wiki" -> "true")).body.left.map {
            case e: UnexpectedStatusCode[?] if e.body.toString.contains("Wiki access not granted") =>
              s"Unauthorized: ${me.username} is not a member of `$lichessTeam`"
            case e => s"Failed to fetch account ${me.username}: ${e.getMessage}"
          }
          _ <- Either.cond(
            account.groups.exists(_.contains(lichessTeam)),
            (),
            s"Unauthorized: ${me.username} is not a member of `$lichessTeam`"
          )
          inviteLink <- Authentik
            .inviteLink(
              s"lichess-${me.username}",
              // `attributes.*` keys are saved to the new user's attributes by the flow's User Write stage
              Map("lichess" -> me.username, "attributes.lichess" -> me.username)
            )
            .left
            .map(e => s"Failed to create invitation for ${me.username}: ${e.getMessage}")
          _ = scribe.info(s"Success: Invite link generated for ${me.username}")
        yield cask.Response(
          "",
          headers = Seq(Location -> inviteLink.toStringSafe()),
          statusCode = 302
        )
        res.fold(
          errorMsg =>
            scribe.error(errorMsg); cask.Response(errorMsg, statusCode = 500)
          ,
          identity
        )

  @cask.get("/healthcheck")
  def healthcheck(): Response[String] =
    val errors = List(
      Authentik.version(),
      Authentik.canViewUsers(),
      Grafana.org(),
      Twilio.healthcheck(),
      Zulip.healthcheck()
    )
      .collect { case Left(e) => e.getMessage }
    if errors.isEmpty then cask.Response("OK")
    else cask.Response(errors.mkString("\n"), statusCode = 500)

  @cask.post("/twilio/sms")
  def twilioSms(request: cask.Request): cask.Response[String] =
    withTwilioAuth(request, "/twilio/sms") { params =>
      val from = params.getOrElse("From", "Unknown")
      val body = params.getOrElse("Body", "")
      scribe.info(s"SMS from $from: $body")
      Zulip.send(AdminPhone, Zulip.phoneTopicName(EventType.Sms, params), body)
      cask.Response(Twilio.emptyTwiml, headers = Seq(ContentType -> "text/xml"))
    }

  @cask.post("/twilio/call-incoming")
  def twilioCallIncoming(request: cask.Request): cask.Response[String] =
    withTwilioAuth(request, "/twilio/call-incoming") { params =>
      val from = params.getOrElse("From", "Unknown")
      scribe.info(s"Incoming call from $from")
      cask.Response(Twilio.voicemailTwiml, headers = Seq(ContentType -> "text/xml"))
    }

  @cask.post("/twilio/call-complete")
  def twilioCallComplete(request: cask.Request): cask.Response[String] =
    withTwilioAuth(request, "/twilio/call-complete") { params =>
      val from = params.getOrElse("From", "Unknown")
      val recordingUrl = params.getOrElse("RecordingUrl", "")
      scribe.info(s"Voicemail from $from: $recordingUrl")
      val transcription = params.getOrElse("TranscriptionText", "No transcription")
      val voicemailLine = (for
        bytes <- Twilio.downloadRecording(recordingUrl)
        uri <- Zulip.uploadFile("voicemail.mp3", bytes)
      yield s":voicemail: [voicemail.mp3]($uri)") match
        case Right(ref) => s"Voicemail: $ref"
        case Left(e) =>
          scribe.warn(s"Failed to attach voicemail: ${e.getMessage}")
          s"*Voicemail:* $recordingUrl.mp3"
      Zulip.send(
        AdminPhone,
        Zulip.phoneTopicName(EventType.Call, params),
        s"$voicemailLine\n*Transcription:*\n```quote\n$transcription\n```"
      )
      cask.Response(Twilio.hangupTwiml, headers = Seq(ContentType -> "text/xml"))
    }

  private def withTwilioAuth(request: cask.Request, path: String)(
      f: Map[String, String] => cask.Response[String]
  ): cask.Response[String] =
    val params = Twilio.parseFormData(request.text())
    val signature = Option(request.exchange.getRequestHeaders.getFirst("X-Twilio-Signature"))
    if signature.exists(Twilio.validateSignature(path, params, _)) then f(params)
    else
      scribe.warn(s"Invalid Twilio signature for $path")
      cask.Response("Unauthorized", statusCode = 403)

  private val devMode = sys.env.get("AUTHENTIK_HOST").isEmpty

  @cask.post("/api/v3/stages/invitation/invitations/")
  def devAuthentikInvitations() =
    if devMode then
      cask.Response(
        """{"pk":"dev-invitation-token"}""",
        headers = Seq(ContentType -> "application/json")
      )
    else cask.Response("", statusCode = 404)

  @cask.get("/api/v3/admin/version/")
  def devAuthentikVersion() =
    if devMode then cask.Response("{}", headers = Seq(ContentType -> "application/json"))
    else cask.Response("", statusCode = 404)

  @cask.get("/api/v3/core/users/")
  def devAuthentikUsers(
      @unused page_size: Option[String] = None,
      @unused username: Option[String] = None,
      @unused include_groups: Option[String] = None
  ) =
    if devMode then
      cask.Response(
        """{"results":[{"groups_obj":[{"name":"grafana-mods"}]}]}""",
        headers = Seq(ContentType -> "application/json")
      )
    else cask.Response("", statusCode = 404)

  @cask.get("/if/flow/:flowSlug")
  def devAuthentikFlow(flowSlug: String, itoken: Option[String] = None) =
    if devMode then
      cask.Response(s"Success: Emulated enrollment for $flowSlug with token ${itoken.getOrElse("none")}")
    else cask.Response("", statusCode = 404)

  private def retryWithBackoff[E, A](attempts: Int, delayMs: Long)(f: => Either[E, A]): Either[E, A] =
    f match
      case right @ Right(_) => right
      case left if attempts <= 1 => left
      case _ =>
        Thread.sleep(delayMs)
        retryWithBackoff(attempts - 1, delayMs * 2)(f)

  private lazy val authentikWebhookSecret = Env.get("AUTHENTIK_WEBHOOK_SECRET", "test-secret")

  @cask.post("/authentik-event/:secretKey")
  def authentikEvent(secretKey: String, request: cask.Request) =
    if secretKey != authentikWebhookSecret then
      scribe.warn(s"Received request with invalid secret key: $secretKey")
      cask.Response("Unauthorized", statusCode = 401)
    else
      val rawBody = request.text()
      scribe.info(rawBody)
      decode[AuthentikEventPayload](rawBody) match
        case Left(e) =>
          scribe.error(s"Failed to decode JSON payload: ${e.getMessage}")
          cask.Response(s"Invalid JSON: ${e.getMessage}")
        case Right(payload) =>
          if payload.body.exists(_.contains("Grafana")) then
            val result = for
              email <- payload.event_user_email.toRight("Missing user email in event")
              username <- payload.event_user_username.toRight("Missing username in event")
              user <- retryWithBackoff(3, 1000)(Grafana.lookupUser(email)).left.map(e =>
                s"Failed to lookup Grafana user $username $email: ${e.getMessage}"
              )
              _ <- Grafana
                .addTeamMember(user.id)
                .left
                .map(e => s"Failed to add $username to Grafana team: ${e.getMessage}")
              _ = scribe.info(s"Added $username to Grafana team")
              _ <- syncModUsernamesTeam(username, user.id)
            yield ()
            result.fold(
              errorMsg =>
                scribe.error(errorMsg); cask.Response(errorMsg, statusCode = 500)
              ,
              _ => cask.Response("OK - Event processed successfully")
            )
          else cask.Response("OK - Ignored event")

  // Puts the user in the Grafana mod-usernames team if they're in the Authentik group, and takes them out if not.
  private def syncModUsernamesTeam(username: String, userId: Int): Either[String, Unit] =
    val teamId = Grafana.modUsernamesTeamId
    if teamId.isEmpty then Right(())
    else
      (for
        groups <- Authentik.groups(username)
        wanted = groups.contains(Grafana.modUsernamesGroup)
        members <- Grafana.teamMemberIds(teamId)
        _ <-
          if wanted && !members(userId) then
            Grafana
              .addTeamMember(userId, teamId)
              .map(_ => scribe.info(s"Added $username to Grafana mod-usernames team"))
          else if !wanted && members(userId) then
            Grafana
              .removeTeamMember(userId, teamId)
              .map(_ => scribe.info(s"Removed $username from Grafana mod-usernames team"))
          else Right(())
      yield ()).left.map(e =>
        s"Failed to sync $username's Grafana mod-usernames team membership: ${e.getMessage}"
      )

  initialize()

case class AuthentikEventPayload(
    body: Option[String] = None,
    event_user_email: Option[String] = None,
    event_user_username: Option[String] = None
) derives Decoder
