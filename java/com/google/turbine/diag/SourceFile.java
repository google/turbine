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

package com.google.turbine.diag;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/// A source file.
public class SourceFile {

  private final String path;
  private final Supplier<String> source;

  private final Supplier<LineMap> lineMap = Suppliers.memoize(() -> LineMap.create(source()));

  public SourceFile(String path, String source) {
    this(path, Suppliers.ofInstance(source));
  }

  public SourceFile(String path, Supplier<String> source) {
    this.path = path;
    this.source = source;
  }

  /// Creates a [SourceFile] lazily read as UTF-8 from `file`.
  public static SourceFile fromPath(String path, Path file) {
    return new SourceFile(path, new PathSupplier(file));
  }

  /// Creates a [SourceFile] lazily decoded as UTF-8 from `bytes`.
  public static SourceFile fromUtf8(String path, Supplier<byte[]> bytes) {
    return new SourceFile(path, new Utf8Supplier(bytes));
  }

  /// The path.
  public String path() {
    return path;
  }

  /// The source.
  public String source() {
    return source.get();
  }

  /// Returns `false` if the source was decoded from UTF-8 and therefore its raw characters cannot
  /// contain unpaired UTF-16 surrogates.
  public boolean mayHaveUnpairedSurrogates() {
    // UTF-8 decoding replaces malformed input with U+FFFD and never yields unpaired surrogates.
    return !(source instanceof PathSupplier || source instanceof Utf8Supplier);
  }

  private record PathSupplier(Path path) implements Supplier<String> {
    @Override
    public String get() {
      try {
        return Files.readString(path, UTF_8);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private record Utf8Supplier(Supplier<byte[]> bytes) implements Supplier<String> {
    @Override
    public String get() {
      return new String(bytes.get(), UTF_8);
    }
  }

  /// Returns a substring of the source, memoizing the source in [#lineMap()].
  public String substring(int beginIndex, int endIndex) {
    return lineMap().source().substring(beginIndex, endIndex);
  }

  /// Returns a memoized [LineMap] for this source file.
  public LineMap lineMap() {
    return lineMap.get();
  }

  @Override
  public boolean equals(@Nullable Object obj) {
    if (!(obj instanceof SourceFile that)) {
      return false;
    }
    return Objects.equals(path, that.path) && source.equals(that.source);
  }

  @Override
  public int hashCode() {
    return path != null ? path.hashCode() : 0;
  }
}
