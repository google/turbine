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

package com.google.turbine.main;

import static com.google.common.base.StandardSystemProperty.JAVA_SPECIFICATION_VERSION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.google.auto.value.AutoValue;
import com.google.common.base.Supplier;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.hash.Hashing;
import com.google.common.io.Closer;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.turbine.binder.Binder;
import com.google.turbine.binder.Binder.BindingRequest;
import com.google.turbine.binder.Binder.BindingResult;
import com.google.turbine.binder.Binder.Statistics;
import com.google.turbine.binder.ClassPath;
import com.google.turbine.binder.ClassPathBinder;
import com.google.turbine.binder.CtSymClassBinder;
import com.google.turbine.binder.JimageClassBinder;
import com.google.turbine.binder.Processing;
import com.google.turbine.binder.ProcessorClassLoader;
import com.google.turbine.binder.bound.SourceTypeBoundClass;
import com.google.turbine.binder.sym.ClassSymbol;
import com.google.turbine.cache.StringCache;
import com.google.turbine.deps.Dependencies;
import com.google.turbine.deps.Transitive;
import com.google.turbine.diag.AnnotationProcessingError;
import com.google.turbine.diag.SourceFile;
import com.google.turbine.diag.TurbineError;
import com.google.turbine.lower.Lower;
import com.google.turbine.lower.Lower.Lowered;
import com.google.turbine.options.TurbineOptions;
import com.google.turbine.options.TurbineOptions.ReducedClasspathMode;
import com.google.turbine.options.TurbineOptionsParser;
import com.google.turbine.parallel.TurbineExecutor;
import com.google.turbine.parse.Parser;
import com.google.turbine.proto.DepsProto;
import com.google.turbine.proto.ManifestProto;
import com.google.turbine.proto.ManifestProto.CompilationUnit;
import com.google.turbine.tree.Tree.CompUnit;
import com.google.turbine.zip.Zip;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.OptionalInt;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

/// Main entry point for the turbine CLI.
public final class Main {

  private static final int BUFFER_SIZE = 65536;

  // These attributes are used by JavaBuilder, Turbine, and ijar.
  // They must all be kept in sync.
  static final String MANIFEST_DIR = "META-INF/";
  static final String MANIFEST_NAME = JarFile.MANIFEST_NAME;
  static final Attributes.Name TARGET_LABEL = new Attributes.Name("Target-Label");
  static final Attributes.Name INJECTING_RULE_KIND = new Attributes.Name("Injecting-Rule-Kind");
  static final Attributes.Name ORIGINAL_JAR_PATH = new Attributes.Name("Original-Jar-Path");

  public static void main(String[] args) {
    boolean ok;
    try {
      compile(args);
      ok = true;
    } catch (TurbineError | UsageException e) {
      System.err.println(e.getMessage());
      ok = false;
    } catch (AnnotationProcessingError e) {
      System.err.println(e.getMessage());
      var cause = e.getCause();
      if (cause != null) {
        cause.printStackTrace(System.err);
      }
      ok = false;
    } catch (Throwable turbineCrash) {
      turbineCrash.printStackTrace();
      ok = false;
    }
    System.exit(ok ? 0 : 1);
  }

  /// The result of a turbine invocation.
  @AutoValue
  public abstract static class Result {
    /// Returns `true` if transitive classpath fallback occurred.
    public abstract boolean transitiveClasspathFallback();

    /// The length of the transitive classpath.
    public abstract int transitiveClasspathLength();

    /// The length of the reduced classpath, or [#transitiveClasspathLength] if classpath reduction
    /// is not supported.
    public abstract int reducedClasspathLength();

    public abstract Statistics processorStatistics();

    static Result create(
        boolean transitiveClasspathFallback,
        int transitiveClasspathLength,
        int reducedClasspathLength,
        Statistics processorStatistics) {
      return new AutoValue_Main_Result(
          transitiveClasspathFallback,
          transitiveClasspathLength,
          reducedClasspathLength,
          processorStatistics);
    }
  }

  @CanIgnoreReturnValue
  public static Result compile(String[] args) throws IOException {
    return compile(TurbineOptionsParser.parse(Arrays.asList(args)));
  }

  @CanIgnoreReturnValue
  public static Result compile(TurbineOptions options) throws IOException {
    usage(options);

    try (TurbineExecutor executor =
        TurbineExecutor.create(options.parallel(), options.javacOpts().parallelMinThreshold())) {
      return compile(options, executor);
    }
  }

  private static Result compile(TurbineOptions options, TurbineExecutor executor)
      throws IOException {
    try (Closer closer = Closer.create()) {
      return compile(options, executor, closer);
    }
  }

  private static Result compile(TurbineOptions options, TurbineExecutor executor, Closer closer)
      throws IOException {
    ImmutableList<CompUnit> units =
        parseAll(executor, closer, options.sources(), options.sourceJars());

    ClassPath bootclasspath = closer.register(bootclasspath(executor, options));

    BindingResult bound;
    ReducedClasspathMode reducedClasspathMode = options.reducedClasspathMode();
    if (reducedClasspathMode == ReducedClasspathMode.JAVABUILDER_REDUCED
        && options.directJars().isEmpty()) {
      // the compilation doesn't support reduced classpaths
      // TODO(cushon): make this a usage error, see TODO in Dependencies.reduceClasspath
      reducedClasspathMode = ReducedClasspathMode.NONE;
    }
    boolean transitiveClasspathFallback = false;
    ImmutableList<String> classPath = options.classPath();
    int transitiveClasspathLength = classPath.size();
    int reducedClasspathLength = classPath.size();
    switch (reducedClasspathMode) {
      case NONE -> bound = bind(executor, closer, options, units, bootclasspath, classPath);
      case BAZEL_FALLBACK -> {
        reducedClasspathLength = options.reducedClasspathLength();
        bound = bind(executor, closer, options, units, bootclasspath, classPath);
        transitiveClasspathFallback = true;
      }
      case JAVABUILDER_REDUCED -> {
        Collection<String> reducedClasspath =
            Dependencies.reduceClasspath(classPath, options.directJars(), options.depsArtifacts());
        reducedClasspathLength = reducedClasspath.size();
        try {
          bound = bind(executor, closer, options, units, bootclasspath, reducedClasspath);
        } catch (TurbineError | AnnotationProcessingError e) {
          bound = fallback(executor, closer, options, units, bootclasspath, classPath);
          transitiveClasspathFallback = true;
        }
      }
      case BAZEL_REDUCED -> {
        transitiveClasspathLength = options.fullClasspathLength();
        try {
          bound = bind(executor, closer, options, units, bootclasspath, classPath);
        } catch (TurbineError | AnnotationProcessingError e) {
          writeJdepsForFallback(options);
          return Result.create(
              /* transitiveClasspathFallback= */ true,
              /* transitiveClasspathLength= */ transitiveClasspathLength,
              /* reducedClasspathLength= */ reducedClasspathLength,
              Statistics.empty());
        }
      }
      default -> throw new AssertionError(reducedClasspathMode);
    }

    if (options.outputDeps().isPresent()
        || options.headerCompilationOutput().isPresent()
        || options.output().isPresent()
        || options.outputManifest().isPresent()) {
      Lowered lowered =
          Lower.lowerAll(
              executor,
              options.javacOpts().lowerOptions(),
              bound.units(),
              bound.modules(),
              bound.classPathEnv(),
              options.headerCompilationOutput().isPresent());

      if (options.outputDeps().isPresent()) {
        DepsProto.Dependencies deps =
            Dependencies.collectDeps(
                executor, options.targetLabel(), bootclasspath, bound, lowered.symbols());
        Path path = Path.of(options.outputDeps().get());
        /*
         * TODO: cpovirk - Consider checking outputDeps for validity earlier so that anyone who
         * `--output_deps=/` or similar will get a proper error instead of NPE.
         */
        Files.createDirectories(requireNonNull(path.getParent()));
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(path))) {
          deps.writeTo(os);
        }
      }
      if (options.output().isPresent()) {
        ImmutableMap<String, byte[]> transitive =
            options.headerCompilationOutput().isPresent()
                ? ImmutableMap.of()
                : Transitive.collectDeps(executor, bootclasspath, bound, lowered.classes());
        writeOutput(options, bound.generatedClasses(), lowered.bytes(), transitive);
      }
      if (options.headerCompilationOutput().isPresent()) {
        ImmutableMap<String, byte[]> transitive =
            Transitive.collectDeps(executor, bootclasspath, bound, lowered.classes());
        writeHeaderCompilationOutput(options, lowered.trimmedBytes(), transitive);
      }
      if (options.outputManifest().isPresent()) {
        writeManifestProto(options, bound.units(), bound.generatedSources());
      }
    }

    writeSources(options, bound.generatedSources());
    writeResources(options, bound.generatedClasses());
    return Result.create(
        /* transitiveClasspathFallback= */ transitiveClasspathFallback,
        /* transitiveClasspathLength= */ transitiveClasspathLength,
        /* reducedClasspathLength= */ reducedClasspathLength,
        bound.statistics());
  }

  // don't inline this; we want it to show up in profiles
  private static BindingResult fallback(
      TurbineExecutor executor,
      Closer closer,
      TurbineOptions options,
      ImmutableList<CompUnit> units,
      ClassPath bootclasspath,
      ImmutableList<String> classPath)
      throws IOException {
    return bind(executor, closer, options, units, bootclasspath, classPath);
  }

  /// Writes a jdeps proto that indicates to Blaze that the reduced classpath compilation failed,
  /// and it should fall back to the transitive classpath. Used only when
  /// [ReducedClasspathMode#BAZEL_REDUCED].
  public static void writeJdepsForFallback(TurbineOptions options) throws IOException {
    try (OutputStream os =
        new BufferedOutputStream(Files.newOutputStream(Path.of(options.outputDeps().get())))) {
      DepsProto.Dependencies.newBuilder()
          .setRuleLabel(options.targetLabel().get())
          .setRequiresReducedClasspathFallback(true)
          .build()
          .writeTo(os);
    }
  }

  private static BindingResult bind(
      TurbineExecutor executor,
      Closer closer,
      TurbineOptions options,
      ImmutableList<CompUnit> units,
      ClassPath bootclasspath,
      Collection<String> classpath)
      throws IOException {
    // Close cp on failure instead of registering it with closer upfront so JAVABUILDER_REDUCED
    // fallback releases the reduced classpath's pooled FDs before binding the full classpath.
    ClassPath cp = ClassPathBinder.bindClasspath(executor, toPaths(classpath));
    try {
      BindingResult result =
          Binder.bind(
              executor,
              BindingRequest.builder()
                  .units(units)
                  .classpath(cp)
                  .bootclasspath(bootclasspath)
                  .processorInfo(
                      Processing.initializeProcessors(
                          /* sourceVersion= */ options.languageVersion().sourceVersion(),
                          /* javacopts= */ options.javacOpts(),
                          /* processorNames= */ options.processors(),
                          ProcessorClassLoader.create(
                              /* processorPath= */ options.processorPath(),
                              /* builtinProcessors= */ options.builtinProcessors())))
                  .retainDecls(false)
                  .build());
      closer.register(cp);
      return result;
    } catch (Throwable t) {
      try {
        cp.close();
      } catch (IOException suppressed) {
        t.addSuppressed(suppressed);
      }
      throw t;
    }
  }

  private static void usage(TurbineOptions options) {
    if (options.help()) {
      throw new UsageException();
    }
    if (options.output().isEmpty()
        && options.gensrcOutput().isEmpty()
        && options.resourceOutput().isEmpty()) {
      throw new UsageException(
          "at least one of --output, --gensrc_output, or --resource_output is required");
    }
  }

  private static ClassPath bootclasspath(TurbineExecutor executor, TurbineOptions options)
      throws IOException {
    // if both --release and --bootclasspath are specified, --release wins
    OptionalInt release = options.languageVersion().release();
    if (release.isPresent() && options.system().isPresent()) {
      throw new UsageException("expected at most one of --release and --system");
    }

    if (release.isPresent()) {
      return release(release.getAsInt());
    }

    if (options.system().isPresent()) {
      // look for a jimage in the given JDK
      return JimageClassBinder.bind(options.system().get());
    }

    // the bootclasspath might be empty, e.g. when compiling java.lang
    return ClassPathBinder.bindClasspath(executor, toPaths(options.bootClassPath()));
  }

  private static ClassPath release(int release) throws IOException {
    // Search ct.sym for a matching release
    ClassPath bootclasspath = CtSymClassBinder.bind(release);
    if (bootclasspath != null) {
      return bootclasspath;
    }
    if (release == Integer.parseInt(JAVA_SPECIFICATION_VERSION.value())) {
      // if --release matches the host JDK, use its jimage
      return JimageClassBinder.bindDefault();
    }
    throw new UsageException("not a supported release: " + release);
  }

  static ImmutableList<CompUnit> parseAll(
      TurbineExecutor executor, Iterable<String> sources, Iterable<String> sourceJars)
      throws IOException {
    try (Closer closer = Closer.create()) {
      return parseAll(executor, closer, sources, sourceJars);
    }
  }

  static ImmutableList<CompUnit> parseAll(
      TurbineExecutor executor,
      Closer closer,
      Iterable<String> sources,
      Iterable<String> sourceJars)
      throws IOException {
    ImmutableList.Builder<SourceFile> inputs = ImmutableList.builder();
    for (String source : sources) {
      inputs.add(new SourceFile(source, new PathSupplier(Path.of(source))));
    }
    for (String sourceJar : sourceJars) {
      Zip.ZipIterable iterable = closer.register(new Zip.ZipIterable(Path.of(sourceJar)));
      for (Zip.Entry ze : iterable) {
        String name = ze.name();
        if (name.endsWith(".java")) {
          inputs.add(new SourceFile(name, new ZipEntrySupplier(ze)));
        }
      }
    }
    // Identifiers are frequently repeated across files, so share one cache for the whole
    // compilation.
    StringCache stringCache = new StringCache();
    return executor.map(inputs.build(), input -> Parser.parse(input, stringCache));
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

  private record ZipEntrySupplier(Zip.Entry ze) implements Supplier<String> {
    @Override
    public String get() {
      return new String(ze.data(), UTF_8);
    }
  }

  /// Writes source files generated by annotation processors.
  private static void writeSources(
      TurbineOptions options, ImmutableMap<String, byte[]> generatedSources) throws IOException {
    if (options.gensrcOutput().isEmpty()) {
      return;
    }
    Path path = Path.of(options.gensrcOutput().get());
    if (Files.isDirectory(path)) {
      for (Map.Entry<String, byte[]> source : generatedSources.entrySet()) {
        Path to = path.resolve(source.getKey());
        // TODO: cpovirk - Consider checking gensrcOutput, similar to outputDeps.
        Files.createDirectories(requireNonNull(to.getParent()));
        Files.write(to, source.getValue());
      }
      return;
    }
    try (OutputStream os = Files.newOutputStream(path);
        BufferedOutputStream bos = new BufferedOutputStream(os, BUFFER_SIZE);
        JarOutputStream jos = new JarOutputStream(bos)) {
      writeManifest(jos, manifest());
      for (Map.Entry<String, byte[]> source : generatedSources.entrySet()) {
        addEntry(jos, source.getKey(), source.getValue());
      }
    }
  }

  /// Writes resource files generated by annotation processors.
  private static void writeResources(
      TurbineOptions options, ImmutableMap<String, byte[]> generatedResources) throws IOException {
    if (options.resourceOutput().isEmpty()) {
      return;
    }
    Path path = Path.of(options.resourceOutput().get());
    if (Files.isDirectory(path)) {
      for (Map.Entry<String, byte[]> resource : generatedResources.entrySet()) {
        Path to = path.resolve(resource.getKey());
        // TODO: cpovirk - Consider checking resourceOutput, similar to outputDeps.
        Files.createDirectories(requireNonNull(to.getParent()));
        Files.write(to, resource.getValue());
      }
      return;
    }
    try (OutputStream os = Files.newOutputStream(path);
        BufferedOutputStream bos = new BufferedOutputStream(os, BUFFER_SIZE);
        JarOutputStream jos = new JarOutputStream(bos)) {
      for (Map.Entry<String, byte[]> resource : generatedResources.entrySet()) {
        addEntry(jos, resource.getKey(), resource.getValue());
      }
    }
  }

  /// Writes bytecode to the output jar.
  private static void writeOutput(
      TurbineOptions options,
      Map<String, byte[]> generated,
      Map<String, byte[]> lowered,
      Map<String, byte[]> transitive)
      throws IOException {
    Path path = Path.of(options.output().get());
    try (OutputStream os = Files.newOutputStream(path);
        BufferedOutputStream bos = new BufferedOutputStream(os, BUFFER_SIZE);
        JarOutputStream jos = new JarOutputStream(bos)) {
      if (options.targetLabel().isPresent()) {
        writeManifest(jos, manifest(options));
      }
      for (Map.Entry<String, byte[]> entry : transitive.entrySet()) {
        addEntry(
            jos,
            ClassPathBinder.TRANSITIVE_PREFIX + entry.getKey() + ClassPathBinder.TRANSITIVE_SUFFIX,
            entry.getValue());
      }
      for (Map.Entry<String, byte[]> entry : lowered.entrySet()) {
        addEntry(jos, entry.getKey() + ".class", entry.getValue());
      }
      for (Map.Entry<String, byte[]> entry : generated.entrySet()) {
        addEntry(jos, entry.getKey(), entry.getValue());
      }
    }
  }

  private static void writeHeaderCompilationOutput(
      TurbineOptions options, Map<String, byte[]> trimmed, Map<String, byte[]> transitive)
      throws IOException {
    Path path = Path.of(options.headerCompilationOutput().get());
    try (OutputStream os = Files.newOutputStream(path);
        BufferedOutputStream bos = new BufferedOutputStream(os, BUFFER_SIZE);
        JarOutputStream jos = new JarOutputStream(bos)) {
      Manifest manifest = manifest();
      Attributes attributes = manifest.getMainAttributes();
      options
          .outputRootRelativePath()
          .or(options::output)
          .ifPresent(output -> attributes.put(ORIGINAL_JAR_PATH, output));
      writeManifest(jos, manifest);
      for (Map.Entry<String, byte[]> entry : transitive.entrySet()) {
        addEntry(
            jos,
            ClassPathBinder.TRANSITIVE_PREFIX + entry.getKey() + ClassPathBinder.TRANSITIVE_SUFFIX,
            entry.getValue());
      }
      for (Map.Entry<String, byte[]> entry : trimmed.entrySet()) {
        addEntry(jos, entry.getKey() + ".class", entry.getValue());
      }
    }
  }

  private static void writeManifestProto(
      TurbineOptions options,
      ImmutableMap<ClassSymbol, SourceTypeBoundClass> units,
      ImmutableMap<String, byte[]> generatedSources)
      throws IOException {
    ManifestProto.Manifest.Builder manifest = ManifestProto.Manifest.newBuilder();
    for (Map.Entry<ClassSymbol, SourceTypeBoundClass> e : units.entrySet()) {
      manifest.addCompilationUnit(
          CompilationUnit.newBuilder()
              .setPath(e.getValue().source().path())
              .setPkg(e.getKey().packageName())
              .addTopLevel(e.getKey().simpleName())
              .setGeneratedByAnnotationProcessor(
                  generatedSources.containsKey(e.getValue().source().path()))
              .build());
    }
    try (OutputStream os =
        new BufferedOutputStream(Files.newOutputStream(Path.of(options.outputManifest().get())))) {
      manifest.build().writeTo(os);
    }
  }

  /// Normalize timestamps.
  static final LocalDateTime DEFAULT_TIMESTAMP = LocalDateTime.of(2010, 1, 1, 0, 0, 0);

  private static void addEntry(JarOutputStream jos, String name, byte[] bytes) throws IOException {
    JarEntry je = new JarEntry(name);
    je.setTimeLocal(DEFAULT_TIMESTAMP);
    je.setMethod(ZipEntry.STORED);
    je.setSize(bytes.length);
    je.setCrc(Hashing.crc32().hashBytes(bytes).padToLong());
    jos.putNextEntry(je);
    jos.write(bytes);
  }

  private static void writeManifest(JarOutputStream jos, Manifest manifest) throws IOException {
    addEntry(jos, MANIFEST_DIR, new byte[] {});
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    manifest.write(out);
    addEntry(jos, MANIFEST_NAME, out.toByteArray());
  }

  /// Creates a default [Manifest].
  private static Manifest manifest() {
    Manifest manifest = new Manifest();
    Attributes attributes = manifest.getMainAttributes();
    attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
    Attributes.Name createdBy = new Attributes.Name("Created-By");
    if (attributes.getValue(createdBy) == null) {
      attributes.put(createdBy, "bazel");
    }
    return manifest;
  }

  /// Creates a [Manifest] that includes the target label and injecting rule kind.
  private static Manifest manifest(TurbineOptions turbineOptions) {
    Manifest manifest = manifest();
    Attributes attributes = manifest.getMainAttributes();
    if (turbineOptions.targetLabel().isPresent()) {
      attributes.put(TARGET_LABEL, turbineOptions.targetLabel().get());
    }
    if (turbineOptions.injectingRuleKind().isPresent()) {
      attributes.put(INJECTING_RULE_KIND, turbineOptions.injectingRuleKind().get());
    }
    return manifest;
  }

  private static ImmutableList<Path> toPaths(Iterable<String> paths) {
    ImmutableList.Builder<Path> result = ImmutableList.builder();
    for (String path : paths) {
      result.add(Path.of(path));
    }
    return result.build();
  }

  private Main() {}
}
