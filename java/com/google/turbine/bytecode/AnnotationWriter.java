/*
 * Copyright 2016 Google Inc. All Rights Reserved.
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

package com.google.turbine.bytecode;

import static java.util.Objects.requireNonNull;

import com.google.turbine.bytecode.ClassFile.AnnotationInfo;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue.ArrayValue;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue.ConstTurbineAnnotationValue;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue.ConstTurbineClassValue;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue.ConstValue;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue.EnumConstValue;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.FormalParameterTarget;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.SuperTypeTarget;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.Target;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.ThrowsTarget;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.TypeParameterBoundTarget;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.TypeParameterTarget;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo.TypePath;
import com.google.turbine.model.Const;
import com.google.turbine.model.Const.Value;
import java.util.List;
import java.util.Map;

/// Writes [AnnotationInfo] and [TypeAnnotationInfo] structures to a class file.
final class AnnotationWriter {

  static void writeAnnotation(ConstantPool pool, ByteWriter out, AnnotationInfo annotation) {
    out.writeU2(pool.utf8(annotation.typeName()));
    Map<String, ElementValue> pairs = annotation.elementValuePairs();
    out.writeU2(pairs.size());
    for (Map.Entry<String, ElementValue> entry : pairs.entrySet()) {
      out.writeU2(pool.utf8(entry.getKey()));
      writeElementValue(pool, out, entry.getValue());
    }
  }

  static void writeElementValue(ConstantPool pool, ByteWriter out, ElementValue value) {
    switch (value.kind()) {
      case CONST -> writeConstElementValue(pool, out, ((ConstValue) value).value());
      case ENUM -> {
        EnumConstValue enumValue = (EnumConstValue) value;
        out.writeU1('e');
        out.writeU2(pool.utf8(enumValue.typeName()));
        out.writeU2(pool.utf8(enumValue.constName()));
      }
      case CLASS -> {
        out.writeU1('c');
        out.writeU2(pool.utf8(((ConstTurbineClassValue) value).className()));
      }
      case ARRAY -> {
        List<ElementValue> elements = ((ArrayValue) value).elements();
        int n = elements.size();
        out.writeU1('[');
        out.writeU2(n);
        for (int i = 0; i < n; i++) {
          writeElementValue(pool, out, elements.get(i));
        }
      }
      case ANNOTATION -> {
        out.writeU1('@');
        writeAnnotation(pool, out, ((ConstTurbineAnnotationValue) value).annotation());
      }
    }
  }

  private static void writeConstElementValue(ConstantPool pool, ByteWriter out, Value value) {
    switch (value.constantTypeKind()) {
      case BYTE -> writeConst(out, 'B', pool.integer(((Const.ByteValue) value).value()));
      case CHAR -> writeConst(out, 'C', pool.integer(((Const.CharValue) value).value()));
      case SHORT -> writeConst(out, 'S', pool.integer(((Const.ShortValue) value).value()));
      case DOUBLE -> writeConst(out, 'D', pool.doubleInfo(((Const.DoubleValue) value).value()));
      case FLOAT -> writeConst(out, 'F', pool.floatInfo(((Const.FloatValue) value).value()));
      case INT -> writeConst(out, 'I', pool.integer(((Const.IntValue) value).value()));
      case LONG -> writeConst(out, 'J', pool.longInfo(((Const.LongValue) value).value()));
      case STRING -> writeConst(out, 's', pool.utf8(((Const.StringValue) value).value()));
      case BOOLEAN ->
          writeConst(out, 'Z', pool.integer(((Const.BooleanValue) value).value() ? 1 : 0));
      default -> throw new AssertionError(value.constantTypeKind());
    }
  }

  private static void writeConst(ByteWriter out, char tag, int index) {
    out.writeU1(tag);
    out.writeU2(index);
  }

  static void writeTypeAnnotation(
      ConstantPool pool, ByteWriter out, TypeAnnotationInfo annotation) {
    out.writeU1(annotation.targetType().tag());
    writeTypeAnnotationTarget(out, annotation.target());
    writeTypePath(out, annotation.path());
    writeAnnotation(pool, out, annotation.anno());
  }

  private static void writeTypePath(ByteWriter out, TypePath path) {
    int depthPos = out.reserve(1);
    out.putU1(depthPos, writeTypePathEntries(out, path));
  }

  /// Writes the entries of `path` root-first and returns the number of entries written.
  private static int writeTypePathEntries(ByteWriter out, TypePath path) {
    if (path.kind() == null) {
      return 0;
    }
    int depth = writeTypePathEntries(out, requireNonNull(path.parent()));
    out.writeU1(path.tag());
    out.writeU1(path.typeArgumentIndex());
    return depth + 1;
  }

  private static void writeTypeAnnotationTarget(ByteWriter out, Target target) {
    switch (target.kind()) {
      case EMPTY -> {}
      case TYPE_PARAMETER -> out.writeU1(((TypeParameterTarget) target).index());
      case FORMAL_PARAMETER -> out.writeU1(((FormalParameterTarget) target).index());
      case THROWS -> out.writeU2(((ThrowsTarget) target).index());
      case SUPERTYPE -> out.writeU2(((SuperTypeTarget) target).index());
      case TYPE_PARAMETER_BOUND -> {
        TypeParameterBoundTarget boundTarget = (TypeParameterBoundTarget) target;
        out.writeU1(boundTarget.typeParameterIndex());
        out.writeU1(boundTarget.boundIndex());
      }
    }
  }

  private AnnotationWriter() {}
}
