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

package com.google.turbine.binder;

import static com.google.common.base.StandardSystemProperty.JAVA_CLASS_PATH;
import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.base.Splitter;
import com.google.common.base.Supplier;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.turbine.binder.LazyZipClassPath.LazyJarPath;
import com.google.turbine.binder.bound.ModuleInfo;
import com.google.turbine.binder.bytecode.BytecodeBinder;
import com.google.turbine.binder.bytecode.BytecodeBoundClass;
import com.google.turbine.binder.env.Env;
import com.google.turbine.binder.env.SimpleEnv;
import com.google.turbine.binder.lookup.LookupKey;
import com.google.turbine.binder.lookup.LookupResult;
import com.google.turbine.binder.lookup.PackageScope;
import com.google.turbine.binder.lookup.SimpleTopLevelIndex;
import com.google.turbine.binder.lookup.TopLevelIndex;
import com.google.turbine.binder.sym.ClassSymbol;
import com.google.turbine.binder.sym.ModuleSymbol;
import com.google.turbine.parallel.TurbineExecutor;
import com.google.turbine.testing.TestFds;
import com.google.turbine.tree.Tree.Ident;
import com.google.turbine.zip.Zip;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOError;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * Compares {@link LazyZipClassPath} with {@link #bindClasspathEagerly} on the same jars: every env
 * lookup, top-level index lookup, package lookup, module and resource that the jars' entry names
 * suggest, plus misses.
 */
public final class LazyZipClassPathTest {

  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  /** A class file whose superclass names its origin, so the tests can tell copies apart. */
  private static byte[] classFile(String name, String origin) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(
        Opcodes.V11,
        Opcodes.ACC_PUBLIC,
        name,
        null,
        origin.replace('.', '_').replace('#', '_'),
        null);
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static byte[] moduleInfo(String module) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(Opcodes.V11, Opcodes.ACC_MODULE, "module-info", null, null, null);
    cw.visitModule(module, 0, null).visitEnd();
    cw.visitEnd();
    return cw.toByteArray();
  }

  private static byte[] manifest(@Nullable String originalJarPath) {
    return ("Manifest-Version: 1.0\r\n"
            + (originalJarPath != null ? "Original-Jar-Path: " + originalJarPath + "\r\n" : "")
            + "\r\n")
        .getBytes(UTF_8);
  }

  /**
   * Writes a jar. Class files and transitive classes get class files naming their origin, jars
   * named {@code hdr-*} get manifests with an {@code Original-Jar-Path}, and entries in {@code
   * broken/} get invalid data. An entry may appear up to twice.
   */
  private Path jar(String name, String... entries) throws IOException {
    // ZipOutputStream rejects duplicate names: write later copies under a same-length placeholder
    // name (first char replaced by \u0001) and patch the name bytes afterwards.
    Set<String> seen = new HashSet<>();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    List<String> placeholders = new ArrayList<>();
    try (ZipOutputStream out = new ZipOutputStream(bytes)) {
      int copy = 0;
      for (String entry : entries) {
        String origin = name + "/" + entry + "#" + copy++;
        byte[] data;
        if (entry.startsWith("broken/")) {
          data = new byte[] {1, 2, 3};
        } else if (entry.endsWith("module-info.class")) {
          data = moduleInfo("m." + name.replace(".jar", "").replace('-', '.'));
        } else if (entry.endsWith(".class")) {
          data = classFile(entry.substring(0, entry.length() - ".class".length()), origin);
        } else if (entry.startsWith(ClassPathBinder.TRANSITIVE_PREFIX)
            && entry.endsWith(ClassPathBinder.TRANSITIVE_SUFFIX)) {
          data =
              classFile(
                  entry.substring(
                      ClassPathBinder.TRANSITIVE_PREFIX.length(),
                      entry.length() - ClassPathBinder.TRANSITIVE_SUFFIX.length()),
                  origin);
        } else if (entry.equals("META-INF/MANIFEST.MF")) {
          data = manifest(name.startsWith("hdr") ? "orig/" + origin : null);
        } else {
          data = origin.getBytes(UTF_8);
        }
        String entryName = entry;
        if (!seen.add(entry)) {
          entryName = "\u0001" + entry.substring(1);
          if (placeholders.contains(entryName)) {
            throw new IllegalArgumentException("more than two copies of " + entry);
          }
          placeholders.add(entryName);
        }
        out.putNextEntry(new ZipEntry(entryName));
        out.write(data);
      }
    }
    byte[] zip = bytes.toByteArray();
    for (String placeholder : placeholders) {
      byte[] from = placeholder.getBytes(UTF_8);
      byte[] fixed = null;
      for (String entry : entries) {
        if (placeholder.equals("\u0001" + entry.substring(1))) {
          fixed = entry.getBytes(UTF_8);
        }
      }
      assertThat(fixed).hasLength(from.length);
      for (int i = 0; i + from.length <= zip.length; i++) {
        if (regionMatches(zip, i, from)) {
          System.arraycopy(fixed, 0, zip, i, fixed.length);
        }
      }
    }
    Path path = temp.getRoot().toPath().resolve(name);
    Files.write(path, zip);
    return path;
  }

  private static boolean regionMatches(byte[] bytes, int off, byte[] pattern) {
    for (int k = 0; k < pattern.length; k++) {
      if (bytes[off + k] != pattern[k]) {
        return false;
      }
    }
    return true;
  }

  /** Eager reference implementation of classpath binding for differential testing. */
  private static ClassPath bindClasspathEagerly(TurbineExecutor executor, Collection<Path> paths) {
    var env =
        new Env<ClassSymbol, BytecodeBoundClass>() {
          Map<ClassSymbol, BytecodeBoundClass> map;

          @Override
          public @Nullable BytecodeBoundClass get(ClassSymbol sym) {
            return map.get(sym);
          }
        };
    record Resource(String name, Zip.Entry entry) {}
    record JarResult(
        List<BytecodeBoundClass> classes,
        List<BytecodeBoundClass> transitive,
        List<ModuleInfo> modules,
        List<Resource> resources) {
      JarResult() {
        this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
      }
    }
    ImmutableList<JarResult> results =
        executor.mapChunks(
            ImmutableList.copyOf(paths),
            chunk -> {
              JarResult chunkResult = new JarResult();
              for (Path path : chunk) {
                try {
                  LazyJarPath jarPath = new LazyJarPath(path);
                  for (Zip.Entry ze : new Zip.ZipIterable(path)) {
                    String name = ze.name();
                    if (name.equals("META-INF/MANIFEST.MF")) {
                      jarPath.manifest = ze;
                      continue;
                    }
                    if (name.startsWith(ClassPathBinder.TRANSITIVE_PREFIX)) {
                      if (!name.endsWith(ClassPathBinder.TRANSITIVE_SUFFIX)) {
                        continue;
                      }
                      ClassSymbol sym =
                          new ClassSymbol(
                              name.substring(
                                  ClassPathBinder.TRANSITIVE_PREFIX.length(),
                                  name.length() - ClassPathBinder.TRANSITIVE_SUFFIX.length()));
                      chunkResult.transitive().add(new BytecodeBoundClass(sym, ze, env, jarPath));
                      continue;
                    }
                    if (!name.endsWith(".class")) {
                      chunkResult.resources().add(new Resource(name, ze));
                      continue;
                    }
                    if (name.substring(name.lastIndexOf('/') + 1).equals("module-info.class")) {
                      chunkResult.modules().add(BytecodeBinder.bindModuleInfo(jarPath, ze));
                      continue;
                    }
                    ClassSymbol sym =
                        new ClassSymbol(name.substring(0, name.length() - ".class".length()));
                    chunkResult.classes().add(new BytecodeBoundClass(sym, ze, env, jarPath));
                  }
                } catch (IOException e) {
                  throw new UncheckedIOException("error reading " + path, e);
                }
              }
              return chunkResult;
            });
    Map<ClassSymbol, BytecodeBoundClass> map = new HashMap<>();
    env.map = map;
    SimpleTopLevelIndex.Builder indexBuilder = SimpleTopLevelIndex.builder();
    Map<ModuleSymbol, ModuleInfo> modules = new HashMap<>();
    Map<String, Supplier<byte[]>> resources = new HashMap<>();
    for (JarResult r : results) {
      for (BytecodeBoundClass c : r.classes()) {
        if (map.putIfAbsent(c.sym(), c) == null) {
          indexBuilder.insert(c.sym());
        }
      }
      for (ModuleInfo m : r.modules()) {
        modules.putIfAbsent(new ModuleSymbol(m.name()), m);
      }
      for (Resource resource : r.resources()) {
        resources.put(resource.name(), resource.entry());
      }
    }
    for (JarResult r : results) {
      for (BytecodeBoundClass c : r.transitive()) {
        if (map.putIfAbsent(c.sym(), c) == null) {
          indexBuilder.insert(c.sym());
        }
      }
    }
    SimpleEnv<ModuleSymbol, ModuleInfo> moduleEnv = new SimpleEnv<>(ImmutableMap.copyOf(modules));
    TopLevelIndex index = indexBuilder.build();
    return new ClassPath() {
      @Override
      public Env<ClassSymbol, BytecodeBoundClass> env() {
        return env;
      }

      @Override
      public Env<ModuleSymbol, ModuleInfo> moduleEnv() {
        return moduleEnv;
      }

      @Override
      public TopLevelIndex index() {
        return index;
      }

      @Override
      public @Nullable Supplier<byte[]> resource(String path) {
        return resources.get(path);
      }
    };
  }

  private static ClassPath expected(List<Path> jars) {
    return bindClasspathEagerly(TurbineExecutor.direct(), jars);
  }

  private static ClassPath actual(List<Path> jars) {
    return ClassPathBinder.bindClasspath(TurbineExecutor.direct(), jars);
  }

  /** The class names that the jars' entries suggest. */
  private static Set<String> classNames(List<Path> jars) throws IOException {
    Set<String> classNames = new TreeSet<>();
    for (Path jar : jars) {
      try (ZipFile zip = new ZipFile(jar.toFile())) {
        for (ZipEntry e : zip.stream().toList()) {
          String name = e.getName();
          if (name.endsWith("module-info.class")) {
            // module-info entries are bound into moduleEnv, not classNames.
          } else if (name.endsWith(".class")) {
            classNames.add(name.substring(0, name.length() - ".class".length()));
          } else if (name.startsWith(ClassPathBinder.TRANSITIVE_PREFIX)
              && name.endsWith(ClassPathBinder.TRANSITIVE_SUFFIX)) {
            classNames.add(
                name.substring(
                    ClassPathBinder.TRANSITIVE_PREFIX.length(),
                    name.length() - ClassPathBinder.TRANSITIVE_SUFFIX.length()));
          }
        }
      }
    }
    return classNames;
  }

  /** Names to probe: classes, their package prefixes, nested and missing variants. */
  private static Set<String> probes(Set<String> classNames) {
    Set<String> probes = new TreeSet<>();
    for (String c : classNames) {
      probes.add(c);
      probes.add(c + "/Inner");
      probes.add(c + "$Inner");
      probes.add(c + "x");
      for (int i = c.indexOf('/'); i >= 0; i = c.indexOf('/', i + 1)) {
        probes.add(c.substring(0, i));
      }
    }
    probes.add("java/lang/Object");
    probes.add("Missing");
    probes.add("");
    return probes;
  }

  /**
   * Compares everything the entry names of {@code jars} suggest, plus {@code extraNames}, and
   * returns the lazy classpath.
   */
  @CanIgnoreReturnValue
  private static ClassPath compare(List<Path> jars, String... extraNames) throws IOException {
    return compare(TurbineExecutor.direct(), jars, extraNames);
  }

  @CanIgnoreReturnValue
  private static ClassPath compare(TurbineExecutor executor, List<Path> jars, String... extraNames)
      throws IOException {
    ClassPath expected = expected(jars);
    ClassPath actual = ClassPathBinder.bindClasspath(executor, jars);
    Set<String> classNames = classNames(jars);
    Collections.addAll(classNames, extraNames);
    int found = 0;
    for (String probe : probes(classNames)) {
      if (compareEnv(expected, actual, probe)) {
        found++;
      }
      compareScope(expected, actual, probe);
      comparePackage(expected, actual, probe, classNames);
    }
    assertThat(found).isAtLeast(classNames.isEmpty() ? 0 : 1);

    Set<String> otherNames = new TreeSet<>();
    List<String> modules = new ArrayList<>();
    for (Path jar : jars) {
      try (ZipFile zip = new ZipFile(jar.toFile())) {
        for (ZipEntry e : zip.stream().toList()) {
          otherNames.add(e.getName());
          if (e.getName().endsWith("module-info.class")) {
            byte[] data = zip.getInputStream(e).readAllBytes();
            ModuleInfo info = BytecodeBinder.bindModuleInfo(jar::toString, () -> data);
            modules.add(info.name());
          }
        }
      }
    }
    for (String module : modules) {
      ModuleSymbol sym = new ModuleSymbol(module);
      ModuleInfo e = expected.moduleEnv().get(sym);
      ModuleInfo a = actual.moduleEnv().get(sym);
      assertWithMessage(module).that(a == null).isEqualTo(e == null);
      if (e != null) {
        assertWithMessage(module).that(a.name()).isEqualTo(e.name());
      }
    }
    assertThat(actual.moduleEnv().get(new ModuleSymbol("no.such.module"))).isNull();
    otherNames.add("no/such/resource.txt");
    for (String name : otherNames) {
      Supplier<byte[]> e = expected.resource(name);
      Supplier<byte[]> a = actual.resource(name);
      assertWithMessage("resource %s", name).that(a == null).isEqualTo(e == null);
      if (e != null) {
        assertWithMessage("resource %s", name).that(a.get()).isEqualTo(e.get());
      }
    }
    return actual;
  }

  @CanIgnoreReturnValue
  private static boolean compareEnv(ClassPath expected, ClassPath actual, String name) {
    ClassSymbol sym = new ClassSymbol(name);
    BytecodeBoundClass e = expected.env().get(sym);
    BytecodeBoundClass a = actual.env().get(sym);
    assertWithMessage("env %s", name).that(a == null).isEqualTo(e == null);
    if (e == null) {
      return false;
    }
    assertWithMessage("env %s", name).that(a.sym()).isEqualTo(e.sym());
    assertWithMessage("env %s jarFile", name).that(jarFile(a)).isEqualTo(jarFile(e));
    assertWithMessage("env %s origin", name).that(origin(a)).isEqualTo(origin(e));
    assertWithMessage("env %s is cached", name)
        .that(actual.env().get(new ClassSymbol(name)))
        .isSameInstanceAs(a);
    return true;
  }

  private static String jarFile(@Nullable BytecodeBoundClass c) {
    if (c == null) {
      return "null";
    }
    try {
      return c.jarFile();
    } catch (RuntimeException e) {
      return e.toString();
    }
  }

  /** The superclass, which encodes the jar and entry for the generated class files. */
  private static String origin(@Nullable BytecodeBoundClass c) {
    if (c == null) {
      return "null";
    }
    try {
      ClassSymbol superclass = c.superclass();
      return superclass == null ? "null" : superclass.binaryName();
    } catch (RuntimeException e) {
      return e.toString();
    }
  }

  private static ImmutableList<Ident> idents(String name) {
    ImmutableList.Builder<Ident> idents = ImmutableList.builder();
    for (String bit : Splitter.on('/').split(name)) {
      idents.add(new Ident(0, bit));
    }
    return idents.build();
  }

  private static String scope(ClassPath classPath, String name) {
    LookupKey lookupKey = new LookupKey(idents(name));
    return describe(classPath.index().scope().lookup(lookupKey));
  }

  private static void compareScope(ClassPath expected, ClassPath actual, String name) {
    for (String key : new String[] {name, name.replace('$', '/')}) {
      assertWithMessage("scope %s", key).that(scope(actual, key)).isEqualTo(scope(expected, key));
    }
  }

  private static String describe(@Nullable LookupResult r) {
    if (r == null) {
      return "null";
    }
    StringBuilder sb = new StringBuilder(r.sym().toString()).append(" +");
    for (Ident i : r.remaining()) {
      sb.append(' ').append(i.value());
    }
    return sb.toString();
  }

  private static boolean isPackageName(String name) {
    return !(name.contains("//") || name.startsWith("/") || name.endsWith("/"));
  }

  /** The binary names of the classes of a package scope, in order. */
  private static ImmutableList<String> classes(@Nullable PackageScope scope) {
    if (scope == null) {
      return ImmutableList.of("null");
    }
    ImmutableList.Builder<String> classes = ImmutableList.builder();
    scope.classes().forEach(c -> classes.add(c.binaryName()));
    return classes.build();
  }

  private static void comparePackage(
      ClassPath expected, ClassPath actual, String name, Set<String> classNames) {
    if (!isPackageName(name)) {
      return;
    }
    PackageScope e = expected.index().lookupPackage(name);
    PackageScope a = actual.index().lookupPackage(name);
    assertWithMessage("package %s", name).that(a == null).isEqualTo(e == null);
    if (e == null) {
      return;
    }
    assertWithMessage("package %s is cached", name)
        .that(actual.index().lookupPackage(name))
        .isSameInstanceAs(a);
    assertWithMessage("package %s classes", name)
        .that(classes(a))
        .containsExactlyElementsIn(classes(e));
    Set<String> simpleNames = new TreeSet<>(ImmutableList.of("Missing", "Inner", "a/b"));
    for (String c : classNames) {
      String prefix = name.isEmpty() ? "" : name + "/";
      if (c.startsWith(prefix)) {
        String rest = c.substring(prefix.length());
        simpleNames.add(rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest);
      }
    }
    for (String simpleName : simpleNames) {
      LookupKey key = new LookupKey(ImmutableList.of(new Ident(0, simpleName), new Ident(0, "X")));
      assertWithMessage("package %s lookup %s", name, simpleName)
          .that(describe(a.lookup(key)))
          .isEqualTo(describe(e.lookup(key)));
    }
    // Package names with a '/' in a single segment don't exist.
    if (!name.isEmpty()) {
      assertThat(actual.index().lookupPackage(ImmutableList.of(name)))
          .isEqualTo(name.contains("/") ? null : a);
    }
    ImmutableList<String> withEmpty =
        name.isEmpty()
            ? ImmutableList.of("")
            : ImmutableList.<String>builder().addAll(Splitter.on('/').split(name)).add("").build();
    var expectedIndex = expected.index();
    var actualIndex = actual.index();
    IllegalArgumentException expectedEmpty =
        assertThrows(IllegalArgumentException.class, () -> expectedIndex.lookupPackage(withEmpty));
    IllegalArgumentException actualEmpty =
        assertThrows(IllegalArgumentException.class, () -> actualIndex.lookupPackage(withEmpty));
    assertThat(actualEmpty).hasMessageThat().isEqualTo(expectedEmpty.getMessage());
  }

  @Test
  public void classpathJars() throws IOException {
    List<Path> jars = new ArrayList<>();
    for (String entry : Splitter.on(File.pathSeparatorChar).split(JAVA_CLASS_PATH.value())) {
      if (entry.endsWith(".jar") && Files.isRegularFile(Path.of(entry))) {
        jars.add(Path.of(entry));
      }
    }
    assertThat(jars).isNotEmpty();
    assertThat(compare(jars)).isInstanceOf(LazyZipClassPath.class);
    // Reversed: other duplicates win.
    compare(ImmutableList.copyOf(jars).reverse());
  }

  @Test
  public void multiReleaseJarEntry() throws IOException {
    Path mrJar = temp.getRoot().toPath().resolve("mr.jar");
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(mrJar))) {
      out.putNextEntry(new ZipEntry("p/C.class"));
      out.write(classFile("p/C", "java/lang/Object"));
      out.putNextEntry(new ZipEntry("META-INF/versions/9/p/C.class"));
      out.write(classFile("p/C", "java/lang/Object"));
    }
    compare(ImmutableList.of(mrJar));
  }

  @Test
  public void firstWinsAndTransitiveLast() throws IOException {
    Path a =
        jar(
            "a.jar",
            "META-INF/MANIFEST.MF",
            "p/C.class",
            "p/D.class",
            "q/r/E.class",
            "Default.class",
            "META-INF/TRANSITIVE/p/C.turbine",
            "META-INF/TRANSITIVE/t/T.turbine",
            "META-INF/TRANSITIVE/t/U.turbine",
            "META-INF/TRANSITIVE/x.txt",
            "META-INF/TRANSITIVE/x.class",
            "META-INF/TRANSITIVE/",
            "res/a.txt",
            "p/",
            "META-INF/");
    Path b =
        jar(
            "hdr-b.jar",
            "META-INF/MANIFEST.MF",
            "p/C.class",
            "t/T.class",
            "META-INF/TRANSITIVE/t/U.turbine",
            "Default.class",
            "res/a.txt",
            "res/b.txt");
    assertThat(compare(ImmutableList.of(a, b))).isInstanceOf(LazyZipClassPath.class);
    compare(ImmutableList.of(b, a));
  }

  @Test
  public void packageClassCollisions() throws IOException {
    Path a =
        jar(
            "a.jar",
            "p/C.class",
            "p.class", // a class named like an existing package: in the env, not in the index
            "z.class", // a class first ...
            "z/Y.class", // ... so package z can't be created: z/Y is in the env only
            "z/Y/W.class",
            "a/b/c/d/E.class",
            "a/b.class",
            "a/b/c.class",
            "m/n/O.class",
            "m/n.class",
            "m/n/o/P.class",
            "META-INF/TRANSITIVE/a/b/c/d.turbine",
            "META-INF/TRANSITIVE/n/New.turbine",
            "META-INF/TRANSITIVE/k.turbine",
            "k/L.class",
            "Top.class",
            "Top/Nested.class");
    Path b = jar("b.jar", "z/Q.class", "p/q/R.class", "k.class", "Top.class", "q.class");
    assertThat(compare(ImmutableList.of(a, b), "z/Y/W", "Top/Nested", "a/b/c/d"))
        .isInstanceOf(LazyZipClassPath.class);
    compare(ImmutableList.of(b, a), "z/Y/W", "Top/Nested", "a/b/c/d");
  }

  @Test
  public void packageClassOrder() throws IOException {
    // Many children with interleaved classes and packages.
    List<String> entries = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      entries.add("o/C" + (i * 7919 % 1000) + ".class");
      if (i % 3 == 0) {
        entries.add("o/p" + i + "/D.class");
      }
      if (i % 5 == 0) {
        entries.add("T" + i + ".class");
      }
    }
    // Strings with equal String.hashCode() — covers lookupCache slot-collision equals guards.
    entries.add("o/Aa.class");
    entries.add("o/BB.class");
    entries.add("o/AaAa/X.class");
    entries.add("o/BBBB.class");
    entries.add("o/AaBB.class");
    entries.add("Aa/X.class");
    entries.add("BB/Y.class");
    entries.add("AaAa/Z.class");
    entries.add("BBBB/W.class");
    entries.add("AaBB/V.class");
    entries.add("a/X.class");
    entries.add("a/b/Y.class");
    entries.add("ab/Z.class");
    Path a = jar("a.jar", entries.toArray(new String[0]));
    Path b = jar("b.jar", "o/Late.class", "o/C1.class", "o/zz/Z.class", "Default.class");
    assertThat(compare(ImmutableList.of(a, b))).isInstanceOf(LazyZipClassPath.class);
    compare(ImmutableList.of(b, a));
  }

  @Test
  public void packageScopeClassesAreInClasspathOrder() throws IOException {
    Path a =
        jar(
            "order-a.jar",
            "p/Z.class",
            "p/A.class",
            "p/sub/Child.class",
            "p/sub.class",
            "p/M.class",
            "META-INF/TRANSITIVE/p/T1.turbine",
            "META-INF/TRANSITIVE/p/B.turbine");
    Path b =
        jar(
            "order-b.jar",
            "p/B.class",
            "p/A.class",
            "p/C.class",
            "META-INF/TRANSITIVE/p/T2.turbine",
            "META-INF/TRANSITIVE/p/T1.turbine");

    ClassPath ab = actual(ImmutableList.of(a, b));
    assertThat(classes(ab.index().lookupPackage("p")))
        .containsExactly("p/Z", "p/A", "p/M", "p/B", "p/C", "p/T1", "p/T2")
        .inOrder();

    ClassPath ba = actual(ImmutableList.of(b, a));
    assertThat(classes(ba.index().lookupPackage("p")))
        .containsExactly("p/B", "p/A", "p/C", "p/Z", "p/M", "p/T2", "p/T1")
        .inOrder();
  }

  @Test
  public void bindingIsLazy() throws IOException {
    Path a =
        jar(
            "lazy.jar",
            "Default.class",
            "a/A.class",
            "a/b/B.class",
            "a/b/c/C.class",
            "deep/mid/Leaf.class",
            "other/Other.class",
            "res/hello.txt");

    LazyZipClassPath lazy = (LazyZipClassPath) actual(ImmutableList.of(a));
    // Nothing is bound immediately after bindClasspath.
    assertThat(lazy.boundPackageCount()).isEqualTo(0);

    // Resource lookups do not bind any package.
    assertThat(lazy.resource("res/hello.txt")).isNotNull();
    assertThat(lazy.resource("res/missing.txt")).isNull();
    assertThat(lazy.boundPackageCount()).isEqualTo(0);

    // Missing-package env lookups do not bind any package.
    assertThat(lazy.env().get(new ClassSymbol("no/such/Cls"))).isNull();
    assertThat(lazy.boundPackageCount()).isEqualTo(0);

    // Looking up a class binds only its own package.
    assertThat(lazy.env().get(new ClassSymbol("other/Other"))).isNotNull();
    assertThat(lazy.boundPackageCount()).isEqualTo(1);
    assertThat(lazy.isPackageBound("other")).isTrue();
    assertThat(lazy.isPackageBound(null)).isFalse();
    assertThat(lazy.isPackageBound("a")).isFalse();
    assertThat(lazy.isPackageBound("a/b")).isFalse();

    // Missing top-level subpackages return null without binding the root package.
    assertThat(lazy.index().lookupPackage("no/such")).isNull();
    assertThat(lazy.isPackageBound(null)).isFalse();
    assertThat(lazy.boundPackageCount()).isEqualTo(1);

    // Missing nested subpackages bind ancestors checked for class collisions, not the missing leaf.
    assertThat(lazy.index().lookupPackage("a/missing")).isNull();
    assertThat(lazy.isPackageBound(null)).isTrue();
    assertThat(lazy.isPackageBound("a")).isFalse();
    assertThat(lazy.boundPackageCount()).isEqualTo(2);

    // lookupPackage("a/b") checks ancestors ("", "a") for collisions without binding "a/b" itself.
    PackageScope ab = lazy.index().lookupPackage("a/b");
    assertThat(ab).isNotNull();
    assertThat(lazy.isPackageBound("a")).isTrue();
    assertThat(lazy.isPackageBound("a/b")).isFalse();
    assertThat(lazy.isPackageBound("a/b/c")).isFalse();
    assertThat(lazy.boundPackageCount()).isEqualTo(3);

    // Reading classes from a/b binds only a/b, not its subpackage a/b/c.
    assertThat(ab.classes()).containsExactly(new ClassSymbol("a/b/B"));
    assertThat(lazy.isPackageBound("a/b")).isTrue();
    assertThat(lazy.isPackageBound("a/b/c")).isFalse();
    assertThat(lazy.boundPackageCount()).isEqualTo(4);

    // Pure intermediate packages with no direct classes are never bound during descent.
    assertThat(lazy.index().lookupPackage("deep/mid")).isNotNull();
    assertThat(lazy.isPackageBound("deep")).isFalse();
    assertThat(lazy.isPackageBound("deep/mid")).isFalse();
    assertThat(lazy.boundPackageCount()).isEqualTo(4);

    // Looking up a default-package class binds only the root package.
    LazyZipClassPath defaultOnly = (LazyZipClassPath) actual(ImmutableList.of(a));
    assertThat(defaultOnly.env().get(new ClassSymbol("Default"))).isNotNull();
    assertThat(defaultOnly.boundPackageCount()).isEqualTo(1);
    assertThat(defaultOnly.isPackageBound(null)).isTrue();
  }

  @Test
  public void manifests() throws IOException {
    Path twoManifests =
        jar("hdr-two.jar", "META-INF/MANIFEST.MF", "t/A.class", "META-INF/MANIFEST.MF");
    Path plain = jar("plain.jar", "META-INF/MANIFEST.MF", "u/V.class");
    Path hdr = jar("hdr-x.jar", "u/W.class", "META-INF/MANIFEST.MF");
    assertThat(compare(ImmutableList.of(twoManifests, plain, hdr)))
        .isInstanceOf(LazyZipClassPath.class);
  }

  @Test
  public void duplicateEntriesInOneJar() throws IOException {
    Path dup = jar("dup.jar", "d/A.class", "d/A.class", "META-INF/TRANSITIVE/d/B.turbine");
    Path res = jar("dupres.jar", "r/a.txt", "META-INF/TRANSITIVE/d/B.turbine", "r/a.txt");
    assertThat(compare(ImmutableList.of(dup, res))).isInstanceOf(LazyZipClassPath.class);
  }

  @Test
  public void modules() throws IOException {
    Path a = jar("modA.jar", "module-info.class", "ma/A.class");
    Path b = jar("modB.jar", "META-INF/versions/9/module-info.class", "mb/B.class");
    Path c = jar("modC.jar", "module-info.class");
    assertThat(compare(ImmutableList.of(a, b, c))).isInstanceOf(LazyZipClassPath.class);
  }

  @Test
  public void nonAsciiResources() throws IOException {
    Path a = jar("a.jar", "p/C.class", "res/\u00f1.txt", "META-INF/\u00fc/x.txt");
    assertThat(compare(ImmutableList.of(a))).isInstanceOf(LazyZipClassPath.class);
  }

  @Test
  public void nonAsciiClassNames() throws IOException {
    Path base = jar("base.jar", "p/C.class", "Default.class");
    int n = 0;
    for (String[] entries :
        new String[][] {
          {"\u00e9/A.class", "p/C.class"},
          {"\u00fc/\u03a9.class", "\u00fc/\u03a9/Nested.class", "\u00fc/B.class"},
          {"\u00e9.class", "\u00e9/Shadowed.class"},
          {"META-INF/TRANSITIVE/\u00e9.turbine", "META-INF/TRANSITIVE/\u00fc/\u03a9.turbine"},
        }) {
      Path nonAscii = jar("nonascii" + n++ + ".jar", entries);
      assertThat(compare(ImmutableList.of(base, nonAscii))).isInstanceOf(LazyZipClassPath.class);
      assertThat(compare(ImmutableList.of(nonAscii, base))).isInstanceOf(LazyZipClassPath.class);
    }
  }

  @Test
  public void emptySegmentClassNames() throws IOException {
    Path base = jar("base.jar", "p/C.class", "Default.class");
    int n = 0;
    for (String[] entries :
        new String[][] {
          {"/Lead.class"},
          {"a//B.class"},
          {"a/.class"},
          {".class"},
          {"META-INF/TRANSITIVE/.turbine"},
          {"META-INF/TRANSITIVE//x.turbine"},
          {"META-INF/TRANSITIVE/x/.turbine"},
        }) {
      Path odd = jar("odd" + n++ + ".jar", entries);
      ClassPath cp = compare(ImmutableList.of(base, odd));
      assertThat(cp).isInstanceOf(LazyZipClassPath.class);
      assertThat(cp.env().get(new ClassSymbol("p/C"))).isNotNull();
      for (String entry : entries) {
        String binaryName =
            entry.endsWith(".class")
                ? entry.substring(0, entry.length() - ".class".length())
                : entry.substring(
                    ClassPathBinder.TRANSITIVE_PREFIX.length(),
                    entry.length() - ClassPathBinder.TRANSITIVE_SUFFIX.length());
        assertThat(cp.env().get(new ClassSymbol(binaryName))).isNotNull();
      }
    }
  }

  @Test
  public void defaultPackageOnly() throws IOException {
    compare(ImmutableList.of(jar("d.jar", "A.class", "B.class")));
    compare(ImmutableList.of(jar("e.jar", "x/A.class")));
    assertThat(compare(ImmutableList.of())).isInstanceOf(LazyZipClassPath.class);
  }

  /** Asserts that both implementations throw the same exception for {@code jars}. */
  private static void assertSameError(List<Path> jars) throws Exception {
    try (TurbineExecutor parallel = TurbineExecutor.create(/* parallel= */ true, 0)) {
      for (TurbineExecutor executor : ImmutableList.of(TurbineExecutor.direct(), parallel)) {
        Throwable expected =
            assertThrows(Throwable.class, () -> bindClasspathEagerly(executor, jars));
        Throwable actual =
            assertThrows(Throwable.class, () -> ClassPathBinder.bindClasspath(executor, jars));
        assertThat(actual.getClass()).isEqualTo(expected.getClass());
        assertThat(actual).hasMessageThat().isEqualTo(expected.getMessage());
      }
    }
  }

  private static int lastIndexOf(byte[] bytes, byte[] pattern) {
    for (int i = bytes.length - pattern.length; i >= 0; i--) {
      if (regionMatches(bytes, i, pattern)) {
        return i;
      }
    }
    throw new AssertionError();
  }

  private static void assertBadCenError(List<Path> jars, Path badJar) throws Exception {
    UncheckedIOException direct = assertThrows(UncheckedIOException.class, () -> actual(jars));
    assertThat(direct).hasMessageThat().isEqualTo("error reading " + badJar);
    assertThat(direct).hasCauseThat().isInstanceOf(ZipException.class);
    assertThat(direct).hasCauseThat().hasMessageThat().contains("bad CEN header");
    try (TurbineExecutor parallel = TurbineExecutor.create(/* parallel= */ true, 0)) {
      Throwable thrown =
          assertThrows(Throwable.class, () -> ClassPathBinder.bindClasspath(parallel, jars));
      assertThat(thrown.getCause()).isInstanceOf(UncheckedIOException.class);
      assertThat(thrown.getCause()).hasMessageThat().isEqualTo(direct.getMessage());
      assertThat(thrown.getCause()).hasCauseThat().isInstanceOf(ZipException.class);
      assertThat(thrown.getCause()).hasCauseThat().hasMessageThat().contains("bad CEN header");
    }
  }

  /** Copies {@code jar}, with a bad signature in the last central directory header. */
  private Path badSignature(Path jar) throws IOException {
    byte[] bytes = Files.readAllBytes(jar);
    int cen = lastIndexOf(bytes, new byte[] {'P', 'K', 1, 2});
    bytes[cen + 2] = 9;
    Path bad = temp.getRoot().toPath().resolve("bad-" + jar.getFileName());
    Files.write(bad, bytes);
    return bad;
  }

  @Test
  public void errors() throws Exception {
    Path missing = temp.getRoot().toPath().resolve("missing.jar");
    Path good = jar("good.jar", "p/C.class");
    UncheckedIOException e =
        assertThrows(UncheckedIOException.class, () -> actual(ImmutableList.of(good, missing)));
    assertThat(e).hasMessageThat().isEqualTo("error reading " + missing);
    assertSameError(ImmutableList.of(good, missing));

    Path bad = badSignature(jar("bad.jar", "p/C.class", "p/D.class"));
    assertBadCenError(ImmutableList.of(good, bad), bad);
    assertBadCenError(ImmutableList.of(good, bad, missing), bad);
    assertSameError(ImmutableList.of(good, missing, bad));

    Path brokenModule = jar("broken.jar", "q/A.class", "broken/module-info.class", "q/B.class");
    assertSameError(ImmutableList.of(good, brokenModule, missing));
    assertSameError(ImmutableList.of(good, missing, brokenModule));

    // Errors after non-ASCII or malformed names, in the same jar.
    Path oddThenBad = badSignature(jar("odd.jar", "\u00e9/A.class", "p/D.class"));
    assertBadCenError(ImmutableList.of(good, oddThenBad, missing), oddThenBad);
    Path oddThenBrokenModule =
        jar("odd-broken.jar", "/Lead.class", "broken/module-info.class", "q/B.class");
    assertSameError(ImmutableList.of(oddThenBrokenModule, missing));
    assertSameError(ImmutableList.of(good, jar("odd2.jar", "a//B.class"), missing));

    Path notAZip = temp.newFile("not-a-zip.jar").toPath();
    Files.writeString(notAZip, "hello");
    assertSameError(ImmutableList.of(good, notAZip));
  }

  @Test
  public void parallelExecutor() throws Exception {
    List<Path> jars = new ArrayList<>();
    for (int j = 0; j < 12; j++) {
      List<String> entries = new ArrayList<>();
      for (int i = 0; i < 50; i++) {
        entries.add("p" + (i % 7) + "/C" + (i + j) % 60 + ".class");
      }
      entries.add("META-INF/TRANSITIVE/t/T" + (j % 3) + ".turbine");
      entries.add("res/r" + (j % 4) + ".txt");
      jars.add(jar("j" + j + ".jar", entries.toArray(new String[0])));
    }
    try (TurbineExecutor executor = TurbineExecutor.create(/* parallel= */ true, 0)) {
      assertThat(compare(executor, jars)).isInstanceOf(LazyZipClassPath.class);
    }
  }

  @Test
  public void concurrentLookups() throws Exception {
    List<Path> jars = new ArrayList<>();
    for (int j = 0; j < 3; j++) {
      List<String> entries = new ArrayList<>();
      for (int p = 0; p < 20; p++) {
        for (int c = 0; c < 15; c++) {
          entries.add("a/p" + p + "/C" + (c + 5 * j) + ".class");
        }
        entries.add("a/p" + p + "/s" + j + "/D.class");
      }
      entries.add("a/p3/C1/E.class"); // a package that collides with a class
      entries.add("a/p4.class"); // a class that collides with a package
      entries.add("C1.class");
      entries.add("META-INF/TRANSITIVE/a/p5/C" + (40 + j) + ".turbine");
      entries.add("META-INF/MANIFEST.MF");
      entries.add("res/shared.txt");
      jars.add(jar("hdr-c" + j + ".jar", entries.toArray(new String[0])));
    }
    ClassPath expected = expected(jars);
    List<String> probes = new ArrayList<>(probes(classNames(jars)));

    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < 10; round++) {
        try (ClassPath actual = actual(jars)) {
          assertThat(actual).isInstanceOf(LazyZipClassPath.class);
          CountDownLatch start = new CountDownLatch(1);
          List<Future<Object[][]>> futures = new ArrayList<>();
          for (int t = 0; t < threads; t++) {
            // Some threads look up the names in the same order, others in different orders.
            Random random = new Random(t % 4 == 0 ? 0 : 31L * round + t);
            futures.add(
                pool.submit(() -> {
                  List<Integer> order = new ArrayList<>();
                  for (int i = 0; i < probes.size(); i++) {
                    order.add(i);
                  }
                  Collections.shuffle(order, random);
                  start.await();
                  Object[][] results = new Object[probes.size()][2];
                  for (int i : order) {
                    String name = probes.get(i);
                    results[i][0] = actual.env().get(new ClassSymbol(name));
                    results[i][1] = isPackageName(name) ? actual.index().lookupPackage(name) : null;
                  }
                  assertThat(actual.resource("res/shared.txt").get())
                      .isEqualTo(expected.resource("res/shared.txt").get());
                  return results;
                }));
          }
          start.countDown();
          List<Object[][]> results = new ArrayList<>();
          for (Future<Object[][]> future : futures) {
            results.add(future.get());
          }
          Object[][] first = results.getFirst();
          for (int i = 0; i < probes.size(); i++) {
            String probe = probes.get(i);
            for (Object[][] result : results) {
              assertWithMessage("env %s", probe).that(result[i][0]).isSameInstanceAs(first[i][0]);
              assertWithMessage("package %s", probe)
                  .that(result[i][1])
                  .isSameInstanceAs(first[i][1]);
            }
          }
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void fileDescriptorsAreBoundedAndClosed() throws Exception {
    int jarCount = 80;
    List<Path> jars = new ArrayList<>();
    for (int i = 0; i < jarCount; i++) {
      jars.add(
          jar(
              "hdr-fd-" + i + ".jar",
              "META-INF/MANIFEST.MF",
              "p" + i + "/C" + i + ".class",
              "res/r" + i + ".txt"));
    }

    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try (TurbineExecutor executor = TurbineExecutor.create(/* parallel= */ true, 0);
        ClassPath cp = ClassPathBinder.bindClasspath(executor, jars)) {
      assertThat(cp).isInstanceOf(LazyZipClassPath.class);
      // Scan FDs are closed immediately after reading each jar's central directory.
      TestFds.assertOpenFdsUnder(temp.getRoot().toPath(), 0);

      // Concurrently read classes, manifests, and resources across more jars than the pool cap.
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        int seed = t;
        futures.add(
            pool.submit(() -> {
              List<Integer> order = new ArrayList<>();
              for (int i = 0; i < jarCount; i++) {
                order.add(i);
              }
              Collections.shuffle(order, new Random(seed * 31L + 7));
              start.await();
              for (int i : order) {
                BytecodeBoundClass c = cp.env().get(new ClassSymbol("p" + i + "/C" + i));
                assertThat(c).isNotNull();
                assertThat(c.superclass().binaryName()).contains("hdr-fd-" + i);
                assertThat(c.jarFile()).contains("orig/hdr-fd-" + i);
                assertThat(new String(cp.resource("res/r" + i + ".txt").get(), UTF_8))
                    .contains("hdr-fd-" + i);
              }
              return null;
            }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      TestFds.assertOpenFdsAtMost(temp.getRoot().toPath(), FileChannelPool.DEFAULT_MAX_OPEN);
    } finally {
      pool.shutdownNow();
    }

    TestFds.assertOpenFdsUnder(temp.getRoot().toPath(), 0);

    // Closing the classpath releases pooled channels and rejects subsequent unread entry reads.
    ClassPath closedCp = actual(ImmutableList.of(jars.getFirst()));
    BytecodeBoundClass unread = closedCp.env().get(new ClassSymbol("p0/C0"));
    assertThat(unread).isNotNull();
    closedCp.close();
    IOError error = assertThrows(IOError.class, unread::superclass);
    assertThat(error).hasCauseThat().isInstanceOf(ClosedChannelException.class);
  }

  @Test
  public void interruptedReaderDoesNotPoisonSharedClassPath() throws Exception {
    Path j = jar("shared-interrupt.jar", "p/A.class", "p/B.class");
    try (ClassPath cp = actual(ImmutableList.of(j))) {
      // Prime the pool with an open channel for j.
      assertThat(cp.env().get(new ClassSymbol("p/A")).superclass().binaryName())
          .contains("shared-interrupt");

      BytecodeBoundClass b = cp.env().get(new ClassSymbol("p/B"));
      ExecutorService executor = Executors.newSingleThreadExecutor();
      try {
        Future<?> future =
            executor.submit(() -> {
              Thread.currentThread().interrupt();
              IOError err = assertThrows(IOError.class, b::superclass);
              assertThat(err).hasCauseThat().isInstanceOf(ClosedByInterruptException.class);
              return null;
            });
        future.get();
      } finally {
        executor.shutdownNow();
      }

      // Another uninterrupted reader can still read p/B on a fresh channel.
      assertThat(cp.env().get(new ClassSymbol("p/B")).superclass().binaryName())
          .contains("shared-interrupt");
    }
    TestFds.assertOpenFdsUnder(temp.getRoot().toPath(), 0);
  }

  @Test
  public void scanClosesChannelOnMalformedModuleInfo() throws IOException {
    Path badJar = temp.getRoot().toPath().resolve("bad-module.jar");
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(badJar))) {
      out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      out.write(manifest("orig/bad-module.jar"));
      out.putNextEntry(new ZipEntry("module-info.class"));
      out.write(new byte[] {1, 2, 3, 4});
    }
    var _ = assertThrows(AssertionError.class, () -> actual(ImmutableList.of(badJar)));
    TestFds.assertOpenFdsUnder(temp.getRoot().toPath(), 0);
  }
}
