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

import com.google.common.collect.ImmutableList;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo;
import com.google.turbine.bytecode.ClassFile.AnnotationInfo.ElementValue;
import com.google.turbine.bytecode.ClassFile.MethodInfo.ParameterInfo;
import com.google.turbine.bytecode.ClassFile.ModuleInfo;
import com.google.turbine.bytecode.ClassFile.ModuleInfo.ExportInfo;
import com.google.turbine.bytecode.ClassFile.ModuleInfo.OpenInfo;
import com.google.turbine.bytecode.ClassFile.ModuleInfo.ProvideInfo;
import com.google.turbine.bytecode.ClassFile.ModuleInfo.RequireInfo;
import com.google.turbine.bytecode.ClassFile.ModuleInfo.UseInfo;
import com.google.turbine.bytecode.ClassFile.RecordInfo;
import com.google.turbine.bytecode.ClassFile.RecordInfo.RecordComponentInfo;
import com.google.turbine.bytecode.ClassFile.TypeAnnotationInfo;
import com.google.turbine.model.Const;
import com.google.turbine.model.Const.Value;
import java.util.List;

/// Writes JVMS §4.7 class, field, and method attributes directly to a [ByteWriter].
final class AttributeWriter {

  static void writeFieldAttributes(ConstantPool pool, ByteWriter out, ClassFile.FieldInfo field) {
    int countPos = out.reserve(2);
    int count = 0;
    String signature = field.signature();
    if (signature != null) {
      writeSignature(pool, out, signature);
      count++;
    }
    Value value = field.value();
    if (value != null) {
      writeConstantValue(pool, out, value);
      count++;
    }
    count += writeAnnotations(pool, out, field.annotations());
    count += writeTypeAnnotations(pool, out, field.typeAnnotations());
    out.putU2(countPos, count);
  }

  static void writeMethodAttributes(
      ConstantPool pool, ByteWriter out, ClassFile.MethodInfo method) {
    int countPos = out.reserve(2);
    int count = 0;
    count += writeAnnotations(pool, out, method.annotations());
    count += writeTypeAnnotations(pool, out, method.typeAnnotations());
    String signature = method.signature();
    if (signature != null) {
      writeSignature(pool, out, signature);
      count++;
    }
    count += writeParameterAnnotations(pool, out, method.parameterAnnotations());
    List<String> exceptions = method.exceptions();
    if (!exceptions.isEmpty()) {
      writeClassList(pool, out, "Exceptions", exceptions);
      count++;
    }
    ElementValue defaultValue = method.defaultValue();
    if (defaultValue != null) {
      writeAnnotationDefault(pool, out, defaultValue);
      count++;
    }
    ImmutableList<ParameterInfo> parameters = method.parameters();
    if (!parameters.isEmpty()) {
      writeMethodParameters(pool, out, parameters);
      count++;
    }
    out.putU2(countPos, count);
  }

  static void writeClassAttributes(ConstantPool pool, ByteWriter out, ClassFile classfile) {
    int countPos = out.reserve(2);
    int count = 0;
    List<ClassFile.InnerClass> inners = classfile.innerClasses();
    if (!inners.isEmpty()) {
      writeInnerClasses(pool, out, inners);
      count++;
    }
    count += writeAnnotations(pool, out, classfile.annotations());
    count += writeTypeAnnotations(pool, out, classfile.typeAnnotations());
    String signature = classfile.signature();
    if (signature != null) {
      writeSignature(pool, out, signature);
      count++;
    }
    ModuleInfo module = classfile.module();
    if (module != null) {
      writeModule(pool, out, module);
      count++;
    }
    String nestHost = classfile.nestHost();
    if (nestHost != null) {
      out.writeU2(pool.utf8("NestHost"));
      out.writeU4(2);
      out.writeU2(pool.classInfo(nestHost));
      count++;
    }
    ImmutableList<String> nestMembers = classfile.nestMembers();
    if (!nestMembers.isEmpty()) {
      writeClassList(pool, out, "NestMembers", nestMembers);
      count++;
    }
    RecordInfo record = classfile.record();
    if (record != null) {
      writeRecord(pool, out, record);
      count++;
    }
    List<String> permits = classfile.permits();
    if (!permits.isEmpty()) {
      writeClassList(pool, out, "PermittedSubclasses", permits);
      count++;
    }
    String transitiveJar = classfile.transitiveJar();
    if (transitiveJar != null) {
      out.writeU2(pool.utf8("TurbineTransitiveJar"));
      out.writeU4(2);
      out.writeU2(pool.utf8(transitiveJar));
      count++;
    }
    out.putU2(countPos, count);
  }

  private static void writeSignature(ConstantPool pool, ByteWriter out, String signature) {
    out.writeU2(pool.utf8("Signature"));
    out.writeU4(2);
    out.writeU2(pool.utf8(signature));
  }

  private static void writeConstantValue(ConstantPool pool, ByteWriter out, Value value) {
    out.writeU2(pool.utf8("ConstantValue"));
    out.writeU4(2);
    switch (value.constantTypeKind()) {
      case INT -> out.writeU2(pool.integer(((Const.IntValue) value).value()));
      case CHAR -> out.writeU2(pool.integer(((Const.CharValue) value).value()));
      case SHORT -> out.writeU2(pool.integer(((Const.ShortValue) value).value()));
      case BYTE -> out.writeU2(pool.integer(((Const.ByteValue) value).value()));
      case LONG -> out.writeU2(pool.longInfo(((Const.LongValue) value).value()));
      case DOUBLE -> out.writeU2(pool.doubleInfo(((Const.DoubleValue) value).value()));
      case FLOAT -> out.writeU2(pool.floatInfo(((Const.FloatValue) value).value()));
      case BOOLEAN -> out.writeU2(pool.integer(((Const.BooleanValue) value).value() ? 1 : 0));
      case STRING -> out.writeU2(pool.string(((Const.StringValue) value).value()));
      case NULL -> throw new AssertionError(value.constantTypeKind());
    }
  }

  private static void writeInnerClasses(
      ConstantPool pool, ByteWriter out, List<ClassFile.InnerClass> inners) {
    int n = inners.size();
    out.writeU2(pool.utf8("InnerClasses"));
    out.writeU4(n * 8 + 2);
    out.writeU2(n);
    for (int i = 0; i < n; i++) {
      ClassFile.InnerClass inner = inners.get(i);
      out.writeU2(pool.classInfo(inner.innerClass()));
      out.writeU2(pool.classInfo(inner.outerClass()));
      out.writeU2(pool.utf8(inner.innerName()));
      out.writeU2(inner.access());
    }
  }

  private static void writeClassList(
      ConstantPool pool, ByteWriter out, String name, List<String> classes) {
    int n = classes.size();
    out.writeU2(pool.utf8(name));
    out.writeU4(2 + n * 2);
    out.writeU2(n);
    for (int i = 0; i < n; i++) {
      out.writeU2(pool.classInfo(classes.get(i)));
    }
  }

  private static void writeMethodParameters(
      ConstantPool pool, ByteWriter out, ImmutableList<ParameterInfo> parameters) {
    int n = parameters.size();
    out.writeU2(pool.utf8("MethodParameters"));
    out.writeU4(n * 4 + 1);
    out.writeU1(n);
    for (int i = 0; i < n; i++) {
      ParameterInfo parameter = parameters.get(i);
      String name = parameter.name();
      out.writeU2(name != null ? pool.utf8(name) : 0);
      out.writeU2(parameter.access());
    }
  }

  private static int writeAnnotations(
      ConstantPool pool, ByteWriter out, List<AnnotationInfo> annotations) {
    int n = annotations.size();
    if (n == 0) {
      return 0;
    }
    int count = 0;
    int visible = 0;
    int invisible = 0;
    for (int i = 0; i < n; i++) {
      AnnotationInfo annotation = annotations.get(i);
      if (annotation.typeName().equals("Ljava/lang/Deprecated;")) {
        out.writeU2(pool.utf8("Deprecated"));
        out.writeU4(0);
        count++;
      }
      if (annotation.isRuntimeVisible()) {
        visible++;
      } else {
        invisible++;
      }
    }
    if (visible > 0) {
      writeAnnotationsAttribute(pool, out, "RuntimeVisibleAnnotations", annotations, visible, true);
      count++;
    }
    if (invisible > 0) {
      writeAnnotationsAttribute(
          pool, out, "RuntimeInvisibleAnnotations", annotations, invisible, false);
      count++;
    }
    return count;
  }

  private static void writeAnnotationsAttribute(
      ConstantPool pool,
      ByteWriter out,
      String name,
      List<AnnotationInfo> annotations,
      int count,
      boolean runtimeVisible) {
    out.writeU2(pool.utf8(name));
    int lengthPos = out.beginLength();
    out.writeU2(count);
    for (int i = 0, n = annotations.size(); i < n; i++) {
      AnnotationInfo annotation = annotations.get(i);
      if (annotation.isRuntimeVisible() == runtimeVisible) {
        AnnotationWriter.writeAnnotation(pool, out, annotation);
      }
    }
    out.endLength(lengthPos);
  }

  private static int writeTypeAnnotations(
      ConstantPool pool, ByteWriter out, List<TypeAnnotationInfo> annotations) {
    int n = annotations.size();
    if (n == 0) {
      return 0;
    }
    int visible = 0;
    int invisible = 0;
    for (int i = 0; i < n; i++) {
      if (annotations.get(i).anno().isRuntimeVisible()) {
        visible++;
      } else {
        invisible++;
      }
    }
    int count = 0;
    if (visible > 0) {
      writeTypeAnnotationsAttribute(
          pool, out, "RuntimeVisibleTypeAnnotations", annotations, visible, true);
      count++;
    }
    if (invisible > 0) {
      writeTypeAnnotationsAttribute(
          pool, out, "RuntimeInvisibleTypeAnnotations", annotations, invisible, false);
      count++;
    }
    return count;
  }

  private static void writeTypeAnnotationsAttribute(
      ConstantPool pool,
      ByteWriter out,
      String name,
      List<TypeAnnotationInfo> annotations,
      int count,
      boolean runtimeVisible) {
    out.writeU2(pool.utf8(name));
    int lengthPos = out.beginLength();
    out.writeU2(count);
    for (int i = 0, n = annotations.size(); i < n; i++) {
      TypeAnnotationInfo annotation = annotations.get(i);
      if (annotation.anno().isRuntimeVisible() == runtimeVisible) {
        AnnotationWriter.writeTypeAnnotation(pool, out, annotation);
      }
    }
    out.endLength(lengthPos);
  }

  private static int writeParameterAnnotations(
      ConstantPool pool,
      ByteWriter out,
      ImmutableList<ImmutableList<AnnotationInfo>> paramAnnotations) {
    int numParams = paramAnnotations.size();
    if (numParams == 0) {
      return 0;
    }
    boolean hasVisible = false;
    boolean hasInvisible = false;
    for (int i = 0; i < numParams; i++) {
      ImmutableList<AnnotationInfo> parameterAnnotations = paramAnnotations.get(i);
      for (int j = 0, m = parameterAnnotations.size(); j < m; j++) {
        if (parameterAnnotations.get(j).isRuntimeVisible()) {
          hasVisible = true;
        } else {
          hasInvisible = true;
        }
      }
    }
    int count = 0;
    if (hasVisible) {
      writeParameterAnnotationsAttribute(
          pool, out, "RuntimeVisibleParameterAnnotations", paramAnnotations, true);
      count++;
    }
    if (hasInvisible) {
      writeParameterAnnotationsAttribute(
          pool, out, "RuntimeInvisibleParameterAnnotations", paramAnnotations, false);
      count++;
    }
    return count;
  }

  private static void writeParameterAnnotationsAttribute(
      ConstantPool pool,
      ByteWriter out,
      String name,
      ImmutableList<ImmutableList<AnnotationInfo>> paramAnnotations,
      boolean runtimeVisible) {
    int numParams = paramAnnotations.size();
    out.writeU2(pool.utf8(name));
    int lengthPos = out.beginLength();
    out.writeU1(numParams);
    for (int i = 0; i < numParams; i++) {
      ImmutableList<AnnotationInfo> parameterAnnotations = paramAnnotations.get(i);
      int countPos = out.reserve(2);
      int count = 0;
      for (int j = 0, m = parameterAnnotations.size(); j < m; j++) {
        AnnotationInfo annotation = parameterAnnotations.get(j);
        if (annotation.isRuntimeVisible() == runtimeVisible) {
          AnnotationWriter.writeAnnotation(pool, out, annotation);
          count++;
        }
      }
      out.putU2(countPos, count);
    }
    out.endLength(lengthPos);
  }

  private static void writeAnnotationDefault(
      ConstantPool pool, ByteWriter out, ElementValue value) {
    out.writeU2(pool.utf8("AnnotationDefault"));
    int lengthPos = out.beginLength();
    AnnotationWriter.writeElementValue(pool, out, value);
    out.endLength(lengthPos);
  }

  private static void writeModule(ConstantPool pool, ByteWriter out, ModuleInfo module) {
    // Backpatch the attribute name after writing the module body to preserve the constant pool
    // insertion order of the previous temporary-buffer implementation.
    int namePos = out.reserve(2);
    int lengthPos = out.beginLength();

    out.writeU2(pool.moduleInfo(module.name()));
    out.writeU2(module.flags());
    String version = module.version();
    out.writeU2(version != null ? pool.utf8(version) : 0);

    ImmutableList<RequireInfo> requires = module.requires();
    out.writeU2(requires.size());
    for (int i = 0, n = requires.size(); i < n; i++) {
      RequireInfo require = requires.get(i);
      out.writeU2(pool.moduleInfo(require.moduleName()));
      out.writeU2(require.flags());
      String requireVersion = require.version();
      out.writeU2(requireVersion != null ? pool.utf8(requireVersion) : 0);
    }

    ImmutableList<ExportInfo> exports = module.exports();
    out.writeU2(exports.size());
    for (int i = 0, n = exports.size(); i < n; i++) {
      ExportInfo export = exports.get(i);
      out.writeU2(pool.packageInfo(export.moduleName()));
      out.writeU2(export.flags());
      ImmutableList<String> modules = export.modules();
      out.writeU2(modules.size());
      for (int j = 0, m = modules.size(); j < m; j++) {
        out.writeU2(pool.moduleInfo(modules.get(j)));
      }
    }

    ImmutableList<OpenInfo> opens = module.opens();
    out.writeU2(opens.size());
    for (int i = 0, n = opens.size(); i < n; i++) {
      OpenInfo open = opens.get(i);
      out.writeU2(pool.packageInfo(open.moduleName()));
      out.writeU2(open.flags());
      ImmutableList<String> modules = open.modules();
      out.writeU2(modules.size());
      for (int j = 0, m = modules.size(); j < m; j++) {
        out.writeU2(pool.moduleInfo(modules.get(j)));
      }
    }

    ImmutableList<UseInfo> uses = module.uses();
    out.writeU2(uses.size());
    for (int i = 0, n = uses.size(); i < n; i++) {
      out.writeU2(pool.classInfo(uses.get(i).descriptor()));
    }

    ImmutableList<ProvideInfo> provides = module.provides();
    out.writeU2(provides.size());
    for (int i = 0, n = provides.size(); i < n; i++) {
      ProvideInfo provide = provides.get(i);
      out.writeU2(pool.classInfo(provide.descriptor()));
      ImmutableList<String> impls = provide.implDescriptors();
      out.writeU2(impls.size());
      for (int j = 0, m = impls.size(); j < m; j++) {
        out.writeU2(pool.classInfo(impls.get(j)));
      }
    }

    out.putU2(namePos, pool.utf8("Module"));
    out.endLength(lengthPos);
  }

  private static void writeRecord(ConstantPool pool, ByteWriter out, RecordInfo record) {
    out.writeU2(pool.utf8("Record"));
    int lengthPos = out.beginLength();
    ImmutableList<RecordComponentInfo> components = record.recordComponents();
    out.writeU2(components.size());
    for (int i = 0, n = components.size(); i < n; i++) {
      RecordComponentInfo component = components.get(i);
      out.writeU2(pool.utf8(component.name()));
      out.writeU2(pool.utf8(component.descriptor()));
      int countPos = out.reserve(2);
      int count = 0;
      String signature = component.signature();
      if (signature != null) {
        writeSignature(pool, out, signature);
        count++;
      }
      count += writeAnnotations(pool, out, component.annotations());
      count += writeTypeAnnotations(pool, out, component.typeAnnotations());
      out.putU2(countPos, count);
    }
    out.endLength(lengthPos);
  }

  private AttributeWriter() {}
}
