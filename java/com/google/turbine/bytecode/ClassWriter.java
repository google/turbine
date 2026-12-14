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

import java.util.List;

/// Class file writing.
public final class ClassWriter {

  private static final int MAGIC = 0xcafebabe;

  /// Writes a [ClassFile] to bytecode.
  public static byte[] writeClass(ClassFile classfile) {
    ConstantPool pool = new ConstantPool();
    ByteWriter body = new ByteWriter();
    body.writeU2(classfile.access());
    body.writeU2(pool.classInfo(classfile.name()));
    String superName = classfile.superName();
    body.writeU2(superName != null ? pool.classInfo(superName) : 0);

    List<String> interfaces = classfile.interfaces();
    int numInterfaces = interfaces.size();
    body.writeU2(numInterfaces);
    for (int i = 0; i < numInterfaces; i++) {
      body.writeU2(pool.classInfo(interfaces.get(i)));
    }

    List<ClassFile.FieldInfo> fields = classfile.fields();
    int numFields = fields.size();
    body.writeU2(numFields);
    for (int i = 0; i < numFields; i++) {
      writeField(pool, body, fields.get(i));
    }

    List<ClassFile.MethodInfo> methods = classfile.methods();
    int numMethods = methods.size();
    body.writeU2(numMethods);
    for (int i = 0; i < numMethods; i++) {
      writeMethod(pool, body, methods.get(i));
    }

    AttributeWriter.writeClassAttributes(pool, body, classfile);
    return finishClass(pool, body, classfile);
  }

  private static void writeField(ConstantPool pool, ByteWriter body, ClassFile.FieldInfo field) {
    body.writeU2(field.access());
    body.writeU2(pool.utf8(field.name()));
    body.writeU2(pool.utf8(field.descriptor()));
    AttributeWriter.writeFieldAttributes(pool, body, field);
  }

  private static void writeMethod(ConstantPool pool, ByteWriter body, ClassFile.MethodInfo method) {
    body.writeU2(method.access());
    body.writeU2(pool.utf8(method.name()));
    body.writeU2(pool.utf8(method.descriptor()));
    AttributeWriter.writeMethodAttributes(pool, body, method);
  }

  private static byte[] finishClass(ConstantPool pool, ByteWriter body, ClassFile classfile) {
    byte[] result = new byte[8 + pool.serializedSize() + body.position()];
    ByteWriter.putU4(result, 0, MAGIC);
    ByteWriter.putU2(result, 4, classfile.minorVersion());
    ByteWriter.putU2(result, 6, classfile.majorVersion());
    body.copyTo(result, pool.copyTo(result, 8));
    return result;
  }

  private ClassWriter() {}
}
