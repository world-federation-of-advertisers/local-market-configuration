/*
 * Copyright 2026 The Cross-Media Measurement Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * you may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.halo_cmm.tools

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldOptions
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorSet
import com.google.protobuf.DescriptorProtos.MessageOptions
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto
import java.nio.file.Path
import kotlin.io.path.outputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.wfanet.measurement.api.v2alpha.EventAnnotationsProto
import org.wfanet.measurement.api.v2alpha.EventDescriptor
import org.wfanet.measurement.api.v2alpha.EventFieldDescriptor
import org.wfanet.measurement.api.v2alpha.EventFieldDescriptor.ReportingFeature
import org.wfanet.measurement.api.v2alpha.EventTemplateDescriptor

class CompareEventTemplatesTest {
  @get:Rule val temporaryFolder = TemporaryFolder()

  @Test
  fun `adding and retiring fields in newer versions preserves the baseline`() {
    val baseline = descriptor(currentVersion = 3)
    val candidate = descriptor(currentVersion = 5, ageRemoved = 5, parentalStatusAdded = 5)

    assertTrue(CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues.isEmpty())
  }

  @Test
  fun `introducing a field in a supported version fails`() {
    val baseline = descriptor(currentVersion = 3)
    val candidate = descriptor(currentVersion = 5, parentalStatusAdded = 3)

    assertEquals(
      listOf("$EVENT_TYPE v3: population field common.parental_status was added"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `retiring a field in a supported version fails`() {
    val baseline = descriptor(currentVersion = 3)
    val candidate = descriptor(currentVersion = 5, ageRemoved = 3)

    assertEquals(
      listOf("$EVENT_TYPE v3: population field common.age_group was removed"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `renumbering an enum breaks every version exposing it`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 6, ageNumber = 2)

    assertEquals(
      listOf(
        "$EVENT_TYPE v2: population field common.age_group was changed",
        "$EVENT_TYPE v3: population field common.age_group was changed",
        "$EVENT_TYPE v4: population field common.age_group was changed",
      ),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `moving a published population field from v4 to v6 fails`() {
    val baseline = descriptor(currentVersion = 4, parentalStatusAdded = 4)
    val candidate = descriptor(currentVersion = 6, parentalStatusAdded = 6)

    assertEquals(
      listOf("$EVENT_TYPE v4: population field common.parental_status was removed"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `renaming the enclosing message changes its protected field paths`() {
    val baseline = descriptor(currentVersion = 2)
    val candidate = descriptor(currentVersion = 2, commonType = "CommonV2")

    assertEquals(
      listOf("$EVENT_TYPE v2: population field common.age_group was changed"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `moving the population fields into a oneof changes their compatibility`() {
    val baseline = descriptor(currentVersion = 2, parentalStatusAdded = 2)
    val candidate = descriptor(currentVersion = 2, parentalStatusAdded = 2, sharedOneof = true)

    assertEquals(
      listOf(
        "$EVENT_TYPE v2: population field common.age_group was changed",
        "$EVENT_TYPE v2: population field common.parental_status was changed",
      ),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `reporting-only fields can change in a published version`() {
    val baseline = descriptor(currentVersion = 4, deviceTypeAdded = 4)
    val candidate = descriptor(currentVersion = 4, deviceTypeAdded = 3)

    assertTrue(CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues.isEmpty())
  }

  @Test
  fun `dropping population membership fails even if the field remains filterable`() {
    val baseline = descriptor(currentVersion = 2)
    val candidate =
      descriptor(currentVersion = 2) {
        setOptions(fieldOptions(versionAdded = 2, populationAttribute = false))
      }

    assertEquals(
      listOf("$EVENT_TYPE v2: population field common.age_group was removed"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `changing reporting features does not change a population field contract`() {
    val baseline = descriptor(currentVersion = 2)
    val candidate =
      descriptor(currentVersion = 2) {
        setOptions(fieldOptions(versionAdded = 2, reportingFeature = ReportingFeature.GROUPABLE))
      }

    assertTrue(CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues.isEmpty())
  }

  @Test
  fun `a reporting-only field cannot be introduced beyond the current version`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 6, deviceTypeAdded = 7)

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals(
      "$EVENT_TYPE.common.device_type version_added 7 must be between 0 and current_version 6",
      exception.message,
    )
  }

  @Test
  fun `negative added versions are invalid`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 6, parentalStatusAdded = -1)

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals(
      "$EVENT_TYPE.common.parental_status version_added -1 must be between 0 and current_version 6",
      exception.message,
    )
  }

  @Test
  fun `retirement must be after introduction and no later than the current version`() {
    val baseline = descriptor(currentVersion = 4)

    for (removed in listOf(-1, 1, 2, 7)) {
      val candidate = descriptor(currentVersion = 6, ageRemoved = removed)
      val exception =
        assertThrows(IllegalArgumentException::class.java) {
          CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
        }
      assertEquals(
        "$EVENT_TYPE.common.age_group version_removed $removed must be greater than " +
          "version_added 2 and at most current_version 6",
        exception.message,
      )
    }
  }

  @Test
  fun `decreasing current version fails`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 3)

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals("$EVENT_TYPE current_version decreased from 4 to 3", exception.message)
  }

  @Test
  fun `event field must match the annotated template name`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 4, templateName = "other")

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals("$EVENT_TYPE.common does not match template name other", exception.message)
  }

  @Test
  fun `ordinary template fields must be annotated`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 4) { clearOptions() }

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals(
      "$EVENT_TYPE.common.age_group is missing a template_field annotation",
      exception.message,
    )
  }

  @Test
  fun `annotated template fields must not repeat`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate =
      descriptor(currentVersion = 4) { label = FieldDescriptorProto.Label.LABEL_REPEATED }

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals("$EVENT_TYPE.common.age_group must not be repeated", exception.message)
  }

  @Test
  fun `annotated template fields must use a supported type`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate =
      descriptor(currentVersion = 4) {
        type = FieldDescriptorProto.Type.TYPE_BYTES
        clearTypeName()
      }

    val exception =
      assertThrows(IllegalArgumentException::class.java) {
        CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate)
      }
    assertEquals("$EVENT_TYPE.common.age_group has unsupported type bytes", exception.message)
  }

  private fun descriptor(
    currentVersion: Int,
    ageRemoved: Int = 0,
    ageNumber: Int = 1,
    parentalStatusAdded: Int? = null,
    deviceTypeAdded: Int? = null,
    commonType: String = "Common",
    sharedOneof: Boolean = false,
    templateName: String = "common",
    customizeAgeGroup: FieldDescriptorProto.Builder.() -> Unit = {},
  ): Path {
    val ageGroup =
      EnumDescriptorProto.newBuilder()
        .setName("AgeGroup")
        .addValue(
          EnumValueDescriptorProto.newBuilder().setName("AGE_GROUP_UNSPECIFIED").setNumber(0)
        )
        .addValue(
          EnumValueDescriptorProto.newBuilder().setName("YEARS_18_PLUS").setNumber(ageNumber)
        )
    val common =
      DescriptorProto.newBuilder().apply {
        name = commonType
        setOptions(
          MessageOptions.newBuilder()
            .setExtension(
              EventAnnotationsProto.eventTemplate,
              EventTemplateDescriptor.newBuilder().setName(templateName).build(),
            )
        )
        if (sharedOneof) addOneofDecl(OneofDescriptorProto.newBuilder().setName("demographics"))
        addField(
          FieldDescriptorProto.newBuilder()
            .setName("age_group")
            .setNumber(1)
            .setType(FieldDescriptorProto.Type.TYPE_ENUM)
            .setTypeName(".test.AgeGroup")
            .setOptions(fieldOptions(2, ageRemoved))
            .apply { if (sharedOneof) oneofIndex = 0 }
            .apply(customizeAgeGroup)
        )
        if (parentalStatusAdded != null) {
          addField(
            FieldDescriptorProto.newBuilder()
              .setName("parental_status")
              .setNumber(2)
              .setType(FieldDescriptorProto.Type.TYPE_BOOL)
              .setOptions(fieldOptions(parentalStatusAdded))
              .apply { if (sharedOneof) oneofIndex = 0 }
          )
        }
        if (deviceTypeAdded != null) {
          addField(
            FieldDescriptorProto.newBuilder()
              .setName("device_type")
              .setNumber(3)
              .setType(FieldDescriptorProto.Type.TYPE_INT32)
              .setOptions(fieldOptions(versionAdded = deviceTypeAdded, populationAttribute = false))
          )
        }
      }
    val event =
      DescriptorProto.newBuilder().apply {
        name = "Event"
        setOptions(
          MessageOptions.newBuilder()
            .setExtension(
              EventAnnotationsProto.event,
              EventDescriptor.newBuilder().setCurrentVersion(currentVersion).build(),
            )
        )
        addField(
          FieldDescriptorProto.newBuilder()
            .setName("common")
            .setNumber(1)
            .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
            .setTypeName(".test.$commonType")
        )
      }
    val descriptorSet =
      FileDescriptorSet.newBuilder()
        .addFile(
          FileDescriptorProto.newBuilder()
            .setName("event.proto")
            .setPackage("test")
            .setSyntax("proto3")
            .addDependency(EventAnnotationsProto.getDescriptor().name)
            .addMessageType(event)
            .addMessageType(common)
            .addEnumType(ageGroup)
        )
        .build()
    return temporaryFolder.newFile().toPath().also { path ->
      path.outputStream().use { descriptorSet.writeTo(it) }
    }
  }

  private fun fieldOptions(
    versionAdded: Int,
    versionRemoved: Int = 0,
    populationAttribute: Boolean = true,
    reportingFeature: ReportingFeature = ReportingFeature.FILTERABLE,
  ): FieldOptions =
    FieldOptions.newBuilder()
      .setExtension(
        EventAnnotationsProto.templateField,
        EventFieldDescriptor.newBuilder()
          .setPopulationAttribute(populationAttribute)
          .addReportingFeatures(reportingFeature)
          .setVersionAdded(versionAdded)
          .setVersionRemoved(versionRemoved)
          .build(),
      )
      .build()

  companion object {
    private const val EVENT_TYPE = "test.Event"
  }
}
