/*
 * Copyright 2025 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package connectors

import audit.{AssociationAuditService, AuditService}
import com.google.inject.{ImplementedBy, Inject, Singleton}
import config.AppConfig
import connectors.helper.HeaderUtils
import models.*
import play.api.Logger
import play.api.http.Status.*
import play.api.libs.json.*
import play.api.libs.ws.WSBodyWritables.writeableOf_JsValue
import play.api.mvc.RequestHeader
import uk.gov.hmrc.http.client.HttpClientV2
import uk.gov.hmrc.http.*
import utils.{ErrorHandler, HttpResponseHelper}

import scala.concurrent.{ExecutionContext, Future}

@ImplementedBy(classOf[HipAssociationConnectorImpl])
trait HipAssociationConnector extends AssociationConnector

@Singleton
class HipAssociationConnectorImpl @Inject()(
                                          httpV2Client: HttpClientV2,
                                          appConfig: AppConfig,
                                          headerUtils: HeaderUtils,
                                          auditService: AuditService
                                        )
  extends HipAssociationConnector
    with HttpResponseHelper
    with ErrorHandler
    with AssociationAuditService {

  import HipAssociationConnectorImpl.*

  private val logger = Logger(classOf[AssociationConnector])

  override def getMinimalDetails(idValue: String, idType: String, regime: String)
                                (implicit
                                 headerCarrier: HeaderCarrier,
                                 ec: ExecutionContext,
                                 request: RequestHeader): Future[Either[HttpException, MinimalDetails]] = {

    val minimalDetailsUrl = url"${appConfig.hipPsaMinimalDetailsUrl.format(regime, idType, idValue)}"
    httpV2Client.get(minimalDetailsUrl).setHeader(headerUtils.hipHeader *).execute[HttpResponse] map {
      handleResponseHip(_, minimalDetailsUrl.toString)
    } andThen sendGetMinimalDetailsEvent(idType, idValue)(auditService.sendEvent)
  }

  private def handleResponseHip(response: HttpResponse, url: String): Either[HttpException, MinimalDetails] = {
    response.status match {
      case OK =>
        logger.debug(s"Get minimal details from HIP returned OK with response ${response.json}")
        Right(response.json("success").as[MinimalDetails](using MinimalDetails.minimalDetailsIFReads))
      case _ =>
        Left(handleErrorResponse("Minimal details", url, response))
    }
  }

  private def processResponse(acceptedInvitation: AcceptedInvitation, response: HttpResponse, url: String)
                             (implicit request: RequestHeader, ec: ExecutionContext): Either[HttpException, Unit] = {

    sendAcceptInvitationAuditEvent(acceptedInvitation, response.status,
      if (response.body.isEmpty) None else Some(response.json))(auditService.sendEvent)

    if (response.status == OK) {
      logger.info(s"POST of $url returned successfully")
      Right(())
    } else {
      Left(handleErrorResponse("POST", url, response))
    }
  }

  def acceptInvitation(acceptedInvitation: AcceptedInvitation)
                      (implicit headerCarrier: HeaderCarrier,
                       ec: ExecutionContext,
                       request: RequestHeader): Future[Either[HttpException, Unit]] = {

    implicit val hc: HeaderCarrier = headerCarrier.withExtraHeaders(headerUtils.integrationFrameworkHeader *)
    val url = url"${appConfig.hipCreatePsaAssociationUrl.format(acceptedInvitation.pstr)}"

    val data = Json.toJson(acceptedInvitation)(using writesHipAcceptedInvitation)
    association(url, data, acceptedInvitation, headerUtils.hipHeader)(using hc, implicitly, implicitly)
  }

  private def association(url: java.net.URL, data: JsValue, acceptedInvitation: AcceptedInvitation,
                          headers: Seq[(String, String)])
                         (implicit hc: HeaderCarrier, ec: ExecutionContext,
                          request: RequestHeader): Future[Either[HttpException, Unit]] = {
    logger.debug(s"[Accept-Invitation-Outgoing-Payload] - ${data.toString()}")
    httpV2Client.post(url)
      .setHeader(headers *)
      .withBody(data).execute[HttpResponse] map (processResponse(acceptedInvitation, _, url.toString))
  }
}

private object HipAssociationConnectorImpl {

  private def optional(key: String, value: Option[String]): Map[String, JsValue] = {
    value match {
      case Some(v) => Map(key -> JsString(v))
      case _ => Map.empty
    }
  }

  private val hipAddressWrites: Writes[Address] = Writes {
    case ukAddress: UkAddress =>
      val underlying = Map[String, JsValue](
        "nonUKAddress" -> JsString("false"),
        "addressLine1" -> JsString(ukAddress.addressLine1),
        "postalCode" -> JsString(ukAddress.postalCode),
        "countryCode" -> JsString(ukAddress.countryCode)
      ) ++
        optional("addressLine2", ukAddress.addressLine2) ++
        optional("addressLine3", ukAddress.addressLine3) ++
        optional("addressLine4", ukAddress.addressLine4)
      JsObject(underlying)
    case nonUkAddress: InternationalAddress =>
      val underlying = Map[String, JsValue](
        "nonUKAddress" -> JsString("true"),
        "addressLine1" -> JsString(nonUkAddress.addressLine1),
        "countryCode" -> JsString(nonUkAddress.countryCode)
      ) ++
        optional("addressLine2", nonUkAddress.addressLine2) ++
        optional("addressLine3", nonUkAddress.addressLine3) ++
        optional("addressLine4", nonUkAddress.addressLine4) ++
        optional("postalCode", nonUkAddress.postalCode)
      JsObject(underlying)
  }

  private val writesHipAcceptedInvitation: Writes[AcceptedInvitation] = Writes {
    { invite =>
      val pensionAdviserDetails = invite.pensionAdviserDetails match {
        case Some(adviser) => Json.obj(
          "pensionAdviserDetails" -> Json.obj(
            "name" -> adviser.name,
            "addressDetails" -> hipAddressWrites.writes(adviser.addressDetail),
            "contactDetails" -> Json.obj(
              "email" -> adviser.email
            )
          )
        )
        case _ => Json.obj()
      }

      val declarationDuties: JsObject =
        if (invite.declarationDuties) {
          Json.obj("box5" -> JsBoolean(true))
        } else {
          Json.obj(
            "box6" -> JsBoolean(true)) ++ pensionAdviserDetails
        }

      val declarationDetails = Json.obj(
        "box1" -> invite.declaration,
        "box2" -> invite.declaration,
        "box3" -> invite.declaration,
        "box4" -> invite.declaration
      ) ++ declarationDuties

      Json.obj(
        "psaAssociationIDsDetails" -> Json.obj(
          "inviteeIDType" -> "PSAID",
          "inviteeIDNumber" -> invite.inviteePsaId,
          "inviterPSAID" -> invite.inviterPsaId
        ),
        "psaDeclarationDetails" -> declarationDetails
      )
    }
  }
}
