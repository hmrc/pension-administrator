/*
 * Copyright 2026 HM Revenue & Customs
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

package models.admin

import uk.gov.hmrc.mongoFeatureToggles.model.FeatureFlagName

trait HipMigrationToggle(api: String) extends FeatureFlagName:
  override val name: String = s"api-$api-hip-migration-toggle"
  
case object PsaRegHipMigrationToggle  extends HipMigrationToggle("psa-reg")
case object Api1445HipMigrationToggle extends HipMigrationToggle("1445")
case object Api1442HipMigrationToggle extends HipMigrationToggle("1442")
case object Api1857HipMigrationToggle extends HipMigrationToggle("1857")
case object Api1461HipMigrationToggle extends HipMigrationToggle("1461")
