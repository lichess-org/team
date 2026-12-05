import io.circe.syntax.*
import io.circe.{ Decoder, Encoder }
import sttp.client4.*
import sttp.client4.circe.*
import sttp.model.HttpVersion

object Authentik:
  lazy val backend = DefaultSyncBackend()

  lazy val host = Env.get("AUTHENTIK_HOST", s"http://localhost:${Env.get("PORT", "8080")}")
  lazy val token = Env.get("AUTHENTIK_TOKEN")
  lazy val invitationFlow = Env.get("AUTHENTIK_INVITATION_FLOW", "enrollment-invitation")

  private lazy val baseRequest = basicRequest.auth.bearer(token).httpVersion(HttpVersion.HTTP_1_1)

  def inviteLink(name: String, attrs: Map[String, String] = Map.empty) =
    baseRequest
      .post(uri"$host/api/v3/stages/invitation/invitations/")
      .body(AuthentikInvitationRequest(name, attrs).asJson.noSpaces)
      .contentType("application/json")
      .response(asJson[AuthentikInvitationResponse])
      .send(backend)
      .body
      .map(invite => uri"$host/if/flow/${invitationFlow}/?${Map("itoken" -> invite.pk)}")

  // Names of the groups the user with this username is in; empty if there is no such user.
  def groups(username: String) =
    baseRequest
      .get(uri"$host/api/v3/core/users/?username=$username&include_groups=true")
      .response(asJson[AuthentikUsersResponse])
      .send(backend)
      .body
      .map(_.results.flatMap(_.groups_obj).map(_.name).toSet)

  // Without the "view user" permission Authentik answers 403 or, for a list, hides every user, so an empty list fails too.
  def canViewUsers() =
    baseRequest
      .get(uri"$host/api/v3/core/users/?page_size=1")
      .response(asJson[AuthentikUsersResponse])
      .send(backend)
      .body
      .flatMap(users =>
        if users.results.nonEmpty then Right(())
        else Left(Exception("AUTHENTIK_TOKEN can't view users: give its user the \"view user\" permission"))
      )

  def version() =
    baseRequest
      .get(uri"$host/api/v3/admin/version/")
      .response(asJson[AuthentikVersionResponse])
      .send(backend)
      .body

case class AuthentikInvitationRequest(
    name: String,
    fixed_data: Map[String, String],
    single_use: Boolean = true
) derives Encoder

case class AuthentikInvitationResponse(
    pk: String
) derives Decoder

case class AuthentikVersionResponse() derives Decoder

case class AuthentikGroup(name: String) derives Decoder

case class AuthentikUser(groups_obj: List[AuthentikGroup]) derives Decoder

case class AuthentikUsersResponse(results: List[AuthentikUser]) derives Decoder
