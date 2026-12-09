/*
 * Copyright 2018 Google Inc. All Rights Reserved.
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

package com.google.turbine.binder;

import static com.google.common.base.StandardSystemProperty.JAVA_HOME;
import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.jspecify.annotations.Nullable;

/// Constructs a platform [ClassPath] from the current JDK's ct.sym file.
public final class CtSymClassBinder {

  public static @Nullable ClassPath bind(int version) throws IOException {
    Path ctSym;
    String explicitCtSymPath = System.getProperty("turbine.ctSymPath");
    if (explicitCtSymPath == null) {
      String javaHome = JAVA_HOME.value();
      requireNonNull(javaHome, "attempted to use --release, but JAVA_HOME is not set");
      ctSym = Paths.get(javaHome).resolve("lib/ct.sym");
      if (!Files.exists(ctSym)) {
        throw new IllegalStateException("lib/ct.sym does not exist in " + javaHome);
      }
    } else {
      ctSym = Paths.get(explicitCtSymPath);
      if (!Files.exists(ctSym)) {
        throw new IllegalStateException("ct.sym does not exist at " + ctSym);
      }
    }
    return LazyZipClassPath.bindCtSym(ctSym, formatReleaseVersion(version));
  }

  // ct.sym contains directories whose names are the concatenation of a list of target versions
  // formatted as a single character 0-9 or A-Z (e.g. 789A) and which contain interface class
  // files with a .sig extension.
  // This was updated to use 36 as a radix in https://bugs.openjdk.org/browse/JDK-8245544,
  // it's not clear what the plan is for JDK 36.
  @VisibleForTesting
  static char formatReleaseVersion(int n) {
    if (n <= 4 || n >= 36) {
      throw new IllegalArgumentException("invalid release version: " + n);
    }
    if (n < 10) {
      return (char) ('0' + n);
    } else {
      return (char) ('A' + n - 10);
    }
  }

  private CtSymClassBinder() {}
}
