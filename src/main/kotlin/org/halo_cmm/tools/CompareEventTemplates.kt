/*
 * Copyright 2026 The Cross-Media Measurement Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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

import com.google.protobuf.DescriptorProtos
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorSet
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.Duration
import com.google.protobuf.ExtensionRegistry
import com.google.protobuf.Timestamp
import com.google.protobuf.TypeRegistry
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.system.exitProcess
import org.wfanet.measurement.api.v2alpha.EventAnnotationsProto
import org.wfanet.measurement.api.v2alpha.EventFieldDescriptor
import org.wfanet.measurement.api.v2alpha.MediaTypeProto

/** Validates event descriptors and compares versioned reporting and population fields. */
object CompareEventTemplates {
  internal data class Result(val candidateVersion: Int, val issues: List<String>)

  private data class FieldContract(
    val path: List<PathElement>,
    val annotation: EventFieldDescriptor,
    val mediaType: Int,
    val enumValues: Map<String, Int>,
  )

  private data class PathElement(
    val descriptor: FieldDescriptorProto,
    val hasPresence: Boolean,
    val oneof: String?,
  )

  private data class VersionedField(val added: Int, val removed: Int, val contract: FieldContract) {
    fun isActive(version: Int): Boolean = added <= version && (removed == 0 || version < removed)
  }

  private data class EventTemplate(
    val currentVersion: Int,
    val fields: Map<String, VersionedField>,
  ) {
    fun atVersion(version: Int): Map<String, FieldContract> =
      fields.filterValues { it.isActive(version) }.mapValues { it.value.contract }
  }

  @JvmStatic
  fun main(args: Array<String>) {
    require(args.size == 3) { "Usage: CompareEventTemplates EVENT_TYPE BASELINE.pb CANDIDATE.pb" }
    val eventType = args[0]
    val result = compare(eventType, Path.of(args[1]), Path.of(args[2]))
    if (result.issues.isNotEmpty()) {
      result.issues.forEach { System.err.println(it) }
      exitProcess(1)
    }
    println("$eventType v${result.candidateVersion}: compatible with supported baseline versions")
  }

  internal fun compare(eventType: String, baselinePath: Path, candidatePath: Path): Result {
    val baseline = readTemplate(eventType, baselinePath)
    val candidate = readTemplate(eventType, candidatePath)
    require(candidate.currentVersion >= baseline.currentVersion) {
      "$eventType current_version decreased from ${baseline.currentVersion} to ${candidate.currentVersion}"
    }

    val issues = buildList {
      for (version in 1..baseline.currentVersion) {
        val before = baseline.atVersion(version)
        val after = candidate.atVersion(version)
        for (path in (before.keys + after.keys).sorted()) {
          if (before[path] == after[path]) continue
          val change =
            when (path) {
              !in before -> "added"
              !in after -> "removed"
              else -> "changed"
            }
          add("$eventType v$version: field $path was $change")
        }
      }
    }
    return Result(candidate.currentVersion, issues)
  }

  private fun readTemplate(eventType: String, path: Path): EventTemplate {
    val registry =
      ExtensionRegistry.newInstance().apply {
        add(EventAnnotationsProto.event)
        add(EventAnnotationsProto.eventTemplate)
        add(EventAnnotationsProto.templateField)
      }
    val descriptorSet = path.inputStream().use { FileDescriptorSet.parseFrom(it, registry) }
    val event =
      requireNotNull(buildTypeRegistry(descriptorSet).find(eventType)) {
        "$path does not contain $eventType"
      }
    val currentVersion = event.options.getExtension(EventAnnotationsProto.event).currentVersion
    require(currentVersion >= 1) { "$path: $eventType must have a positive current_version" }

    val fields = buildMap {
      fun addField(path: List<FieldDescriptor>, mediaType: Int) {
        val name = path.joinToString(".") { it.name }
        val contract = fieldContract(path, mediaType, currentVersion, "$eventType.$name")
        if (contract != null) put(name, contract)
      }

      for (template in event.fields) {
        require(
          template.type == FieldDescriptor.Type.MESSAGE &&
            template.messageType.options.hasExtension(EventAnnotationsProto.eventTemplate)
        ) {
          "$eventType.${template.name} does not reference an annotated event template"
        }
        val message = template.messageType
        val annotation = message.options.getExtension(EventAnnotationsProto.eventTemplate)
        require(template.name == annotation.name) {
          "$eventType.${template.name} does not match template name ${annotation.name}"
        }
        val mediaType = annotation.mediaTypeValue
        for (field in message.fields) {
          if (
            field.type == FieldDescriptor.Type.MESSAGE &&
              field.containingOneof != null &&
              field.messageType.fields.any(::isAnnotated)
          ) {
            for (child in field.messageType.fields) {
              addField(listOf(template, field, child), mediaType)
            }
          } else {
            require(isAnnotated(field)) {
              "$eventType.${template.name}.${field.name} is missing a template_field annotation"
            }
            addField(listOf(template, field), mediaType)
          }
        }
      }
    }
    return EventTemplate(currentVersion, fields)
  }

  private fun buildTypeRegistry(descriptorSet: FileDescriptorSet): TypeRegistry {
    val filesByName = descriptorSet.fileList.associateBy { it.name }
    val descriptors =
      listOf(
          DescriptorProtos.getDescriptor(),
          Duration.getDescriptor().file,
          Timestamp.getDescriptor().file,
          EventAnnotationsProto.getDescriptor(),
          MediaTypeProto.getDescriptor(),
        )
        .associateBy { it.name }
        .toMutableMap()
    fun buildFile(name: String): FileDescriptor =
      descriptors.getOrPut(name) {
        val file = filesByName.getValue(name)
        FileDescriptor.buildFrom(file, file.dependencyList.map(::buildFile).toTypedArray())
      }
    return TypeRegistry.newBuilder()
      .add(filesByName.keys.flatMap { buildFile(it).messageTypes })
      .build()
  }

  private fun isAnnotated(field: FieldDescriptor): Boolean =
    field.options.hasExtension(EventAnnotationsProto.templateField)

  private fun fieldContract(
    path: List<FieldDescriptor>,
    mediaType: Int,
    currentVersion: Int,
    fieldName: String,
  ): VersionedField? {
    val field = path.last()
    if (!isAnnotated(field)) return null
    validateFieldShape(field, fieldName)
    val annotation = field.options.getExtension(EventAnnotationsProto.templateField)
    val added = annotation.versionAdded
    val removed = annotation.versionRemoved
    // Zero denotes the original version for `version_added` and no retirement for
    // `version_removed`.
    require(added in 0..currentVersion) {
      "$fieldName version_added $added must be between 0 and current_version $currentVersion"
    }
    require(removed == 0 || (removed > added && removed <= currentVersion)) {
      "$fieldName version_removed $removed must be greater than version_added $added " +
        "and at most current_version $currentVersion"
    }

    val features = annotation.reportingFeaturesValueList.toSortedSet()
    if (!annotation.populationAttribute && features.isEmpty()) return null

    // Preserve behavioral options, including options unknown to this version of the API proto.
    val contractAnnotation =
      annotation
        .toBuilder()
        .clearDisplayName()
        .clearDescription()
        .clearVersionAdded()
        .clearVersionRemoved()
        .clearReportingFeatures()
        .addAllReportingFeaturesValue(features)
        .build()
    val enumValues =
      if (field.type == FieldDescriptor.Type.ENUM) {
        field.enumType.values.associate { it.name to it.number }
      } else {
        emptyMap()
      }
    val iqf = EventFieldDescriptor.ReportingFeature.IMPRESSION_QUALIFICATION_VALUE
    val contract =
      FieldContract(
        path.map(::fieldShape),
        contractAnnotation,
        if (iqf in features) mediaType else 0,
        enumValues,
      )
    return VersionedField(added, removed, contract)
  }

  private fun validateFieldShape(field: FieldDescriptor, fieldName: String) {
    require(!field.isRepeated) { "$fieldName must not be repeated" }
    val supportedType =
      if (field.type == FieldDescriptor.Type.MESSAGE) {
        val messageName = field.messageType.fullName
        messageName == Duration.getDescriptor().fullName ||
          messageName == Timestamp.getDescriptor().fullName
      } else {
        field.type in SUPPORTED_SCALAR_TYPES
      }
    require(supportedType) {
      val typeName =
        if (field.type == FieldDescriptor.Type.MESSAGE) field.messageType.fullName
        else field.type.name.lowercase()
      "$fieldName has unsupported type $typeName"
    }
  }

  private val SUPPORTED_SCALAR_TYPES =
    setOf(
      FieldDescriptor.Type.STRING,
      FieldDescriptor.Type.BOOL,
      FieldDescriptor.Type.ENUM,
      FieldDescriptor.Type.DOUBLE,
      FieldDescriptor.Type.FLOAT,
      FieldDescriptor.Type.INT32,
      FieldDescriptor.Type.INT64,
    )

  private fun fieldShape(field: FieldDescriptor): PathElement =
    PathElement(
      field.toProto().toBuilder().clearOptions().clearOneofIndex().build(),
      field.hasPresence(),
      field.realContainingOneof?.name,
    )
}
