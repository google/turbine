/*
 * Copyright 2026 Google Inc. All Rights Reserved.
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

import java.util.Arrays;

/// A growable big-endian byte buffer with in-place backpatching for class file serialization.
final class ByteWriter {

  private byte[] bytes = new byte[512];
  private int pos;

  int position() {
    return pos;
  }

  void writeU1(int value) {
    ensureCapacity(1);
    bytes[pos++] = (byte) value;
  }

  void writeU2(int value) {
    ensureCapacity(2);
    putU2(bytes, pos, value);
    pos += 2;
  }

  void writeU4(int value) {
    ensureCapacity(4);
    putU4(bytes, pos, value);
    pos += 4;
  }

  /// Reserves `length` bytes at the current position and returns the starting offset.
  int reserve(int length) {
    ensureCapacity(length);
    int start = pos;
    pos += length;
    return start;
  }

  /// Reserves a `u4` length placeholder and returns its offset; see [#endLength].
  int beginLength() {
    return reserve(4);
  }

  /// Backpatches the `u4` at `lengthPos` with the number of bytes written after it.
  void endLength(int lengthPos) {
    putU4(lengthPos, pos - lengthPos - 4);
  }

  void putU1(int offset, int value) {
    bytes[offset] = (byte) value;
  }

  void putU2(int offset, int value) {
    putU2(bytes, offset, value);
  }

  void putU4(int offset, int value) {
    putU4(bytes, offset, value);
  }

  void copyTo(byte[] dest, int destPos) {
    System.arraycopy(bytes, 0, dest, destPos, pos);
  }

  private void ensureCapacity(int extra) {
    int needed = pos + extra;
    if (needed > bytes.length) {
      bytes = Arrays.copyOf(bytes, Math.max(bytes.length * 2, needed));
    }
  }

  static void putU2(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value >>> 8);
    buf[offset + 1] = (byte) value;
  }

  static void putU4(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value >>> 24);
    buf[offset + 1] = (byte) (value >>> 16);
    buf[offset + 2] = (byte) (value >>> 8);
    buf[offset + 3] = (byte) value;
  }
}
