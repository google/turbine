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

import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/// A constant pool builder, used when writing class files.
public class ConstantPool {

  // JVMS Table 4.4-A constant pool tags.
  private static final int UTF8 = 1;
  private static final int INTEGER = 3;
  private static final int FLOAT = 4;
  private static final int LONG = 5;
  private static final int DOUBLE = 6;
  private static final int CLASS_INFO = 7;
  private static final int STRING = 8;
  private static final int MODULE = 19;
  private static final int PACKAGE = 20;

  private static final class DirectByteArrayOutputStream extends ByteArrayOutputStream {
    DirectByteArrayOutputStream(int size) {
      super(size);
    }

    byte[] rawBytes() {
      return buf;
    }
  }

  /// The next available constant pool entry.
  int nextEntry = 1;

  private final DirectByteArrayOutputStream bytes = new DirectByteArrayOutputStream(512);
  private final ByteArrayDataOutput out = ByteStreams.newDataOutput(bytes);

  private final Map<String, Integer> utf8Pool = new HashMap<>();
  private final Map<Integer, Integer> classInfoPool = new HashMap<>();
  private @Nullable Map<Integer, Integer> stringPool;
  private @Nullable Map<Integer, Integer> integerPool;
  private @Nullable Map<Double, Integer> doublePool;
  private @Nullable Map<Float, Integer> floatPool;
  private @Nullable Map<Long, Integer> longPool;
  private @Nullable Map<Integer, Integer> modulePool;
  private @Nullable Map<Integer, Integer> packagePool;

  /// Adds a CONSTANT_Class_info entry to the pool.
  int classInfo(String value) {
    return refEntry(classInfoPool, CLASS_INFO, utf8(value));
  }

  /// Adds a CONSTANT_Utf8_info entry to the pool.
  int utf8(String value) {
    requireNonNull(value);
    Integer existing = utf8Pool.get(value);
    if (existing != null) {
      return existing;
    }
    int index = insert(1);
    utf8Pool.put(value, index);
    out.writeByte(UTF8);
    out.writeUTF(value);
    return index;
  }

  int integer(int value) {
    if (integerPool == null) {
      integerPool = new HashMap<>();
    }
    Integer key = value;
    Integer existing = integerPool.get(key);
    if (existing != null) {
      return existing;
    }
    int index = insert(1);
    integerPool.put(key, index);
    out.writeByte(INTEGER);
    out.writeInt(value);
    return index;
  }

  int longInfo(long value) {
    if (longPool == null) {
      longPool = new HashMap<>();
    }
    Long key = value;
    Integer existing = longPool.get(key);
    if (existing != null) {
      return existing;
    }
    // JVMS 4.4.5: 8-byte constants take two constant pool entries.
    int index = insert(2);
    longPool.put(key, index);
    out.writeByte(LONG);
    out.writeLong(value);
    return index;
  }

  int doubleInfo(double value) {
    if (doublePool == null) {
      doublePool = new HashMap<>();
    }
    Double key = value;
    Integer existing = doublePool.get(key);
    if (existing != null) {
      return existing;
    }
    // JVMS 4.4.5: 8-byte constants take two constant pool entries.
    int index = insert(2);
    doublePool.put(key, index);
    out.writeByte(DOUBLE);
    out.writeDouble(value);
    return index;
  }

  int floatInfo(float value) {
    if (floatPool == null) {
      floatPool = new HashMap<>();
    }
    Float key = value;
    Integer existing = floatPool.get(key);
    if (existing != null) {
      return existing;
    }
    int index = insert(1);
    floatPool.put(key, index);
    out.writeByte(FLOAT);
    out.writeFloat(value);
    return index;
  }

  int string(String value) {
    if (stringPool == null) {
      stringPool = new HashMap<>();
    }
    return refEntry(stringPool, STRING, utf8(value));
  }

  /// Adds a CONSTANT_Module_info entry to the pool.
  int moduleInfo(String value) {
    if (modulePool == null) {
      modulePool = new HashMap<>();
    }
    return refEntry(modulePool, MODULE, utf8(value));
  }

  /// Adds a CONSTANT_Package_info entry to the pool.
  int packageInfo(String value) {
    if (packagePool == null) {
      packagePool = new HashMap<>();
    }
    return refEntry(packagePool, PACKAGE, utf8(value));
  }

  private int refEntry(Map<Integer, Integer> pool, int tag, int utf8) {
    Integer key = utf8;
    Integer existing = pool.get(key);
    if (existing != null) {
      return existing;
    }
    int index = insert(1);
    pool.put(key, index);
    out.writeByte(tag);
    out.writeShort(utf8);
    return index;
  }

  /// Returns the encoded byte length of `constant_pool_count` and `constant_pool[]`.
  int serializedSize() {
    return 2 + bytes.size();
  }

  /// Writes `constant_pool_count` and `constant_pool[]` into `dest` at `offset`, returning the end
  /// offset.
  int copyTo(byte[] dest, int offset) {
    ByteWriter.putU2(dest, offset, nextEntry);
    int length = bytes.size();
    System.arraycopy(bytes.rawBytes(), 0, dest, offset + 2, length);
    return offset + 2 + length;
  }

  private int insert(int width) {
    int entry = nextEntry;
    int next = entry + width;
    if ((next & 0xffff) != next) {
      throw new AssertionError("constant pool has more than 2^16 entries");
    }
    nextEntry = next;
    return entry;
  }
}
