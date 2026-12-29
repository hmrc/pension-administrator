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

package controllers

import models.admin.{Api1442HipMigrationToggle, Api1445HipMigrationToggle}
import models.{AcceptedInvitation, MinimalDetails, SchemeReferenceNumber}
import play.api.Logging
import play.api.libs.json.{JsError, JsSuccess, Json}
import play.api.mvc.*
import repositories.MinimalDetailsCacheRepository
import service.ConnectorService
import uk.gov.hmrc.http.*
import uk.gov.hmrc.mongoFeatureToggles.services.FeatureFlagService
import uk.gov.hmrc.play.bootstrap.backend.controller.BackendController
import utils.{ErrorHandler, FuzzyNameMatcher}

import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}

class AssociationController @Inject()(
                                       connectorService: ConnectorService,
                                       featureFlagService: FeatureFlagService,
                                       minimalDetailsCacheRepository: MinimalDetailsCacheRepository,
                                       psaPspAuth: actions.PsaPspEnrolmentAuthAction,
                                       psaAuth: actions.PsaEnrolmentAuthAction,
                                       schemeAuth: actions.PsaSchemeAuthAction,
                                       cc: ControllerComponents
)(implicit val ec: ExecutionContext)
  extends BackendController(cc)
    with ErrorHandler
    with Logging {

  def getMinimalDetailsSelf: Action[AnyContent] = psaPspAuth.async { implicit request =>
    getRequiredUserParametersFromRequest.fold(
      error => Future.successful(BadRequest(error)),
      { case (id, idType, regime) =>
        getMinimalDetail(id, idType, regime).map {
          case Right(psaDetails) =>
            Ok(Json.toJson(psaDetails))
          case Left(ex) if ex.responseCode == NOT_FOUND =>
            NotFound("no match found")
          case Left(e) =>
            result(e)
        }
      }
    )
  }

  private def getRequiredUserParametersFromRequest(implicit req: actions.PsaPspAuthRequest[?]): Either[String, (String, String, String)] =
    req
      .headers
      .get("loggedInAsPsa")
      .map(_.toBoolean)
      .map { loggedInAsPsa =>
        if (loggedInAsPsa) {
          req.psaId match {
            case Some(psaId) =>
              Right((psaId.id, psaId.name, "poda"))
            case None =>
              Left("PsaId credentials not found")
          }
        } else {
          req.pspId match {
            case Some(pspId) =>
              Right((pspId.id, pspId.name, "podp"))
            case None =>
              Left("PspId credentials not found")
          }
        }
      }
      .getOrElse(Left("No header present loggedInAsPsa [true, false] - Should indicate if user is logged in as a PSA or PSP"))

  private def withRegime(id: String, idType: String, regime: String, name: String)
                        (implicit req: actions.PsaAuthRequest[AnyContent]): Future[Result] =
    getMinimalDetail(id, idType, regime) map {
      case Right(minimalDetails) =>
        if (FuzzyNameMatcher.matches(minimalDetails.name.getOrElse(""), name)) {
          Ok(minimalDetails.email)
        } else {
          Forbidden("Provided user's name doesn't match with stored user's name")
        }
      case Left(e) =>
        result(e)
    }


  private def withParameters(id: String, idType: String, name: String)
                            (implicit req: actions.PsaAuthRequest[AnyContent]): Future[Result] =
    if (idType == "psaid") {
      withRegime(id, idType, regime = "poda", name)
    } else if (idType == "pspid") {
      withRegime(id, idType, regime = "podp", name)
    } else {
      Future.successful(BadRequest("idType must be either psaid or pspid"))
    }

  def getEmailInvitation(srn: SchemeReferenceNumber): Action[AnyContent] =
    (psaAuth andThen schemeAuth(srn)).async { implicit request =>
      (
        request.headers.get("id"),
        request.headers.get("idType"),
        request.headers.get("name")
      ) match {
        case (Some(id), Some(idType), Some(name)) =>
          withParameters(id, idType, name)
        case (id, idType, name) =>
          def printMissingParam(paramName: String, param: Option[String]) = if (param.isEmpty) " " + paramName else ""

          val missingParamErrors =
            Seq("id" -> id, "idType" -> idType, "name" -> name).map {
              case (name, param) => printMissingParam(name, param)
            }.mkString

          Future.successful(BadRequest(s"Missing headers:$missingParamErrors"))
      }
    }

  def acceptInvitation: Action[AnyContent] = psaPspAuth.async {
    implicit request =>
      request
        .body
        .asJson
        .map { json =>
          json.validate[AcceptedInvitation] match {
            case JsSuccess(acceptedInvitation, _) =>
              featureFlagService.get(Api1445HipMigrationToggle).flatMap { toggle =>
                connectorService.getAssociationConnector(toggle.isEnabled).acceptInvitation(acceptedInvitation).map {
                  case Right(_) => Created
                  case Left(e) => result(e)
                }
              }
            case JsError(errors) =>
              Future.failed(new BadRequestException("Bad request received from frontend for accept invitation"))
          }
        }
        .getOrElse(Future.failed(new BadRequestException("No Request Body received for accept invitation")))
  }

  def getEmail: Action[AnyContent] = psaAuth.async {
    implicit request =>
      getMinimalDetail(request.psaId.id, "psaid", "poda") map {
        case Right(psaDetails) =>
          Ok(psaDetails.email)
        case Left(e) =>
          result(e)
      }
  }

  def getName: Action[AnyContent] = psaAuth.async {
    implicit request =>
      getMinimalDetail(request.psaId.id, "psaid", "poda").map {
        case Right(psaDetails) =>
          psaDetails
            .name
            .map(n => Ok(n))
            .getOrElse(throw new NotFoundException("PSA minimal details contains neither individual or organisation name"))
        case Left(e) =>
          result(e)
      }
  }

  private def getMinimalDetail(idValue: String, idType: String, regime: String)
                              (implicit hc: HeaderCarrier, request: RequestHeader): Future[Either[HttpException, MinimalDetails]] =
    minimalDetailsCacheRepository.get(idValue).flatMap {
      case Some(response) =>
        response.validate[MinimalDetails](using MinimalDetails.defaultReads) match {
          case JsSuccess(value, _) =>
            Future.successful(Right(value))
          case JsError(_) =>
            getAndCacheMinimalDetails(idValue, idType, regime)
        }
      case _ =>
        getAndCacheMinimalDetails(idValue, idType, regime)
    }

  private def getAndCacheMinimalDetails(idValue: String, idType: String, regime: String)
                                       (implicit hc: HeaderCarrier, request: RequestHeader): Future[Either[HttpException, MinimalDetails]] =
    featureFlagService.get(Api1442HipMigrationToggle).flatMap { toggle =>
      connectorService.getAssociationConnector(toggle.isEnabled).getMinimalDetails(idValue, idType, regime).flatMap {
        case Right(psaDetails) =>
          minimalDetailsCacheRepository
            .upsert(idValue, Json.toJson(psaDetails))
            .map(_ => Right(psaDetails))
        case Left(e) =>
          Future.successful(Left(e))
      }
    }
}
