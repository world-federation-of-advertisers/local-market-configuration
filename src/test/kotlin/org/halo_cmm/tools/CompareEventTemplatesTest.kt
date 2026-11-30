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
      listOf("$EVENT_TYPE v3: field common.parental_status was added"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `retiring a field in a supported version fails`() {
    val baseline = descriptor(currentVersion = 3)
    val candidate = descriptor(currentVersion = 5, ageRemoved = 3)

    assertEquals(
      listOf("$EVENT_TYPE v3: field common.age_group was removed"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
  }

  @Test
  fun `renumbering an enum breaks supported versions even with the v4 exemption`() {
    val baseline = descriptor(currentVersion = 4)
    val candidate = descriptor(currentVersion = 6, ageNumber = 2)

    assertEquals(
      listOf(
        "$EVENT_TYPE v2: field common.age_group was changed",
        "$EVENT_TYPE v3: field common.age_group was changed",
      ),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate, skippedVersions = setOf(4))
        .issues,
    )
  }

  @Test
  fun `moving a field from v4 to v6 passes only with the v4 exemption`() {
    val baseline = descriptor(currentVersion = 4, parentalStatusAdded = 4)
    val candidate = descriptor(currentVersion = 6, parentalStatusAdded = 6)

    assertEquals(
      listOf("$EVENT_TYPE v4: field common.parental_status was removed"),
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate).issues,
    )
    assertTrue(
      CompareEventTemplates.compare(EVENT_TYPE, baseline, candidate, skippedVersions = setOf(4))
        .issues
        .isEmpty()
    )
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

  private fun descriptor(
    currentVersion: Int,
    ageRemoved: Int = 0,
    ageNumber: Int = 1,
    parentalStatusAdded: Int? = null,
  ): Path {
    val common =
      DescriptorProto.newBuilder().apply {
        name = "Common"
        setOptions(
          MessageOptions.newBuilder()
            .setExtension(
              EventAnnotationsProto.eventTemplate,
              EventTemplateDescriptor.newBuilder().setName("common").build(),
            )
        )
        addEnumType(
          EnumDescriptorProto.newBuilder()
            .setName("AgeGroup")
            .addValue(
              EnumValueDescriptorProto.newBuilder().setName("AGE_GROUP_UNSPECIFIED").setNumber(0)
            )
            .addValue(
              EnumValueDescriptorProto.newBuilder().setName("YEARS_18_PLUS").setNumber(ageNumber)
            )
        )
        addField(
          FieldDescriptorProto.newBuilder()
            .setName("age_group")
            .setNumber(1)
            .setType(FieldDescriptorProto.Type.TYPE_ENUM)
            .setTypeName(".test.Common.AgeGroup")
            .setOptions(populationFieldOptions(2, ageRemoved))
        )
        if (parentalStatusAdded != null) {
          addField(
            FieldDescriptorProto.newBuilder()
              .setName("parental_status")
              .setNumber(2)
              .setType(FieldDescriptorProto.Type.TYPE_BOOL)
              .setOptions(populationFieldOptions(parentalStatusAdded))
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
            .setTypeName(".test.Common")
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
        )
        .build()
    return temporaryFolder.newFile().toPath().also { path ->
      path.outputStream().use { descriptorSet.writeTo(it) }
    }
  }

  private fun populationFieldOptions(versionAdded: Int, versionRemoved: Int = 0): FieldOptions =
    FieldOptions.newBuilder()
      .setExtension(
        EventAnnotationsProto.templateField,
        EventFieldDescriptor.newBuilder()
          .setPopulationAttribute(true)
          .addReportingFeatures(EventFieldDescriptor.ReportingFeature.FILTERABLE)
          .setVersionAdded(versionAdded)
          .setVersionRemoved(versionRemoved)
          .build(),
      )
      .build()

  companion object {
    private const val EVENT_TYPE = "test.Event"
  }
}
