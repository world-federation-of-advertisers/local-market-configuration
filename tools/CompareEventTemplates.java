// Copyright 2026 The Cross-Media Measurement Authors
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.ExtensionRegistry;
import com.google.protobuf.TypeRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.wfanet.measurement.api.v2alpha.EventAnnotationsProto;
import org.wfanet.measurement.api.v2alpha.EventFieldDescriptor;
import org.wfanet.measurement.api.v2alpha.EventFieldGroupingSpec;
import org.wfanet.measurement.api.v2alpha.MediaTypeProto;
import org.wfanet.measurement.common.ProtoReflection;

/** Compares fields used by reporting or population models at each supported template version. */
class CompareEventTemplates {
  private record FieldContract(
      List<Integer> fieldNumbers,
      String type,
      boolean populationAttribute,
      Set<Integer> reportingFeatures,
      int mediaType,
      Map<String, Integer> enumValues,
      EventFieldGroupingSpec groupingSpec) {}

  private record VersionedField(int added, int removed, FieldContract contract) {
    boolean isActive(int version) {
      return added <= version && (removed == 0 || version < removed);
    }
  }

  private record EventTemplate(int currentVersion, Map<String, VersionedField> fields) {
    Map<String, FieldContract> atVersion(int version) {
      Map<String, FieldContract> active = new TreeMap<>();
      fields.forEach(
          (path, field) -> {
            if (field.isActive(version)) {
              active.put(path, field.contract());
            }
          });
      return active;
    }
  }

  public static void main(String[] args) throws IOException {
    String eventType = args[0];
    EventTemplate baseline = readTemplate(eventType, Path.of(args[1]));
    EventTemplate candidate = readTemplate(eventType, Path.of(args[2]));
    if (candidate.currentVersion() < baseline.currentVersion()) {
      throw new IllegalArgumentException(
          eventType
              + " current_version decreased from "
              + baseline.currentVersion()
              + " to "
              + candidate.currentVersion());
    }

    Set<Integer> skipped = new HashSet<>();
    for (int i = 3; i < args.length; i++) {
      skipped.add(Integer.parseInt(args[i]));
    }
    boolean compatible = true;
    for (int version = 1; version <= baseline.currentVersion(); version++) {
      if (skipped.contains(version)) {
        continue;
      }
      Map<String, FieldContract> before = baseline.atVersion(version);
      Map<String, FieldContract> after = candidate.atVersion(version);
      Set<String> paths = new TreeSet<>(before.keySet());
      paths.addAll(after.keySet());
      for (String path : paths) {
        if (!Objects.equals(before.get(path), after.get(path))) {
          String change =
              !before.containsKey(path)
                  ? "added"
                  : !after.containsKey(path) ? "removed" : "changed";
          System.err.printf("%s v%d: field %s was %s%n", eventType, version, path, change);
          compatible = false;
        }
      }
    }
    if (!compatible) {
      System.exit(1);
    }
    System.out.printf(
        "%s v%d: compatible with supported baseline versions%n",
        eventType, candidate.currentVersion());
  }

  private static EventTemplate readTemplate(String eventType, Path path) throws IOException {
    ExtensionRegistry extensions = ExtensionRegistry.newInstance();
    EventAnnotationsProto.registerAllExtensions(extensions);
    FileDescriptorSet descriptorSet =
        FileDescriptorSet.parseFrom(Files.readAllBytes(path), extensions);
    List<FileDescriptor> knownTypes =
        new ArrayList<>(ProtoReflection.INSTANCE.getWELL_KNOWN_TYPES());
    knownTypes.add(EventAnnotationsProto.getDescriptor());
    knownTypes.add(MediaTypeProto.getDescriptor());
    Descriptor event =
        TypeRegistry.newBuilder()
            .add(ProtoReflection.INSTANCE.buildDescriptors(List.of(descriptorSet), knownTypes))
            .build()
            .find(eventType);
    if (event == null) {
      throw new IllegalArgumentException(path + " does not contain " + eventType);
    }
    int currentVersion =
        event.getOptions().getExtension(EventAnnotationsProto.event).getCurrentVersion();
    if (currentVersion < 1) {
      throw new IllegalArgumentException(
          path + ": " + eventType + " must have a positive current_version");
    }

    Map<String, VersionedField> fields = new TreeMap<>();
    for (FieldDescriptor template : event.getFields()) {
      Descriptor message = template.getMessageType();
      int mediaType =
          message
              .getOptions()
              .getExtension(EventAnnotationsProto.eventTemplate)
              .getMediaTypeValue();
      for (FieldDescriptor field : message.getFields()) {
        String fieldPath = template.getName() + "." + field.getName();
        if (field.getType() == FieldDescriptor.Type.MESSAGE
            && field.getContainingOneof() != null
            && field.getMessageType().getFields().stream()
                .anyMatch(CompareEventTemplates::isAnnotated)) {
          for (FieldDescriptor child : field.getMessageType().getFields()) {
            addField(
                fields,
                fieldPath + "." + child.getName(),
                child,
                mediaType,
                List.of(template.getNumber(), field.getNumber(), child.getNumber()));
          }
        } else {
          addField(
              fields,
              fieldPath,
              field,
              mediaType,
              List.of(template.getNumber(), field.getNumber()));
        }
      }
    }
    return new EventTemplate(currentVersion, fields);
  }

  private static boolean isAnnotated(FieldDescriptor field) {
    return field.getOptions().hasExtension(EventAnnotationsProto.templateField);
  }

  private static void addField(
      Map<String, VersionedField> fields,
      String path,
      FieldDescriptor field,
      int mediaType,
      List<Integer> fieldNumbers) {
    if (!isAnnotated(field)) {
      return;
    }
    EventFieldDescriptor annotation =
        field.getOptions().getExtension(EventAnnotationsProto.templateField);
    Set<Integer> features = Set.copyOf(annotation.getReportingFeaturesValueList());
    if (!annotation.getPopulationAttribute() && features.isEmpty()) {
      return;
    }
    String type = field.getType().name();
    Map<String, Integer> enumValues = new TreeMap<>();
    if (field.getType() == FieldDescriptor.Type.ENUM) {
      field
          .getEnumType()
          .getValues()
          .forEach(value -> enumValues.put(value.getName(), value.getNumber()));
    } else if (field.getType() == FieldDescriptor.Type.MESSAGE) {
      type = field.getMessageType().getFullName();
    }
    int iqfFeature = EventFieldDescriptor.ReportingFeature.IMPRESSION_QUALIFICATION_VALUE;
    FieldContract contract =
        new FieldContract(
            fieldNumbers,
            type,
            annotation.getPopulationAttribute(),
            features,
            features.contains(iqfFeature) ? mediaType : 0,
            enumValues,
            annotation.getGroupingSpec());
    fields.put(
        path,
        new VersionedField(annotation.getVersionAdded(), annotation.getVersionRemoved(), contract));
  }
}
