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

import static com.google.turbine.binder.ClassPathBinder.TRANSITIVE_PREFIX;
import static com.google.turbine.binder.ClassPathBinder.TRANSITIVE_SUFFIX;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Supplier;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.errorprone.annotations.concurrent.LazyInit;
import com.google.turbine.binder.bound.ModuleInfo;
import com.google.turbine.binder.bytecode.BytecodeBinder;
import com.google.turbine.binder.bytecode.BytecodeBoundClass;
import com.google.turbine.binder.env.Env;
import com.google.turbine.binder.env.SimpleEnv;
import com.google.turbine.binder.lookup.LookupKey;
import com.google.turbine.binder.lookup.LookupResult;
import com.google.turbine.binder.lookup.PackageScope;
import com.google.turbine.binder.lookup.Scope;
import com.google.turbine.binder.lookup.TopLevelIndex;
import com.google.turbine.binder.sym.ClassSymbol;
import com.google.turbine.binder.sym.ModuleSymbol;
import com.google.turbine.parallel.TurbineExecutor;
import com.google.turbine.tree.Tree.Ident;
import com.google.turbine.zip.Zip;
import java.io.ByteArrayInputStream;
import java.io.IOError;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import org.jspecify.annotations.Nullable;

/// A [ClassPath] of jar files (or of a JDK `ct.sym` archive), whose classes are bound lazily, one
/// package at a time.
///
/// A compilation typically only uses classes from a small fraction of the packages on its
/// classpath, so instead of decoding the name of every class and creating a [ClassSymbol], a
/// [BytecodeBoundClass] and a top-level index entry for each of them up front, this scans the raw
/// entry names of the jars, decodes just the package names, and binds the classes of a package the
/// first time it is used.
///
/// The results are the same as binding every class eagerly in classpath order, where the first
/// class with a given name wins, and building a
/// [com.google.turbine.binder.lookup.SimpleTopLevelIndex] from them, except that
/// [PackageScope#classes] returns classes in classpath order (regular classes before transitive
/// classes) rather than [HashMap] iteration order.
final class LazyZipClassPath implements ClassPath {

  private static final byte[] manifestBytes = "META-INF/MANIFEST.MF".getBytes(UTF_8);
  private static final byte[] transitivePrefixBytes = TRANSITIVE_PREFIX.getBytes(UTF_8);
  private static final byte[] transitiveSuffixBytes = TRANSITIVE_SUFFIX.getBytes(UTF_8);
  private static final byte[] dotClassBytes = ".class".getBytes(UTF_8);
  private static final byte[] moduleInfoBytes = "module-info".getBytes(UTF_8);
  private static final byte[] dotSigBytes = ".sig".getBytes(UTF_8);
  private static final byte[] slashModuleInfoSigBytes = "/module-info.sig".getBytes(UTF_8);
  private static final byte[] metaInfBytes = "META-INF/".getBytes(UTF_8);
  private static final byte[] kotlinModuleBytes = ".kotlin_module".getBytes(UTF_8);

  /// Returns a classpath of the given jars.
  static ClassPath bind(TurbineExecutor executor, Collection<Path> paths) {
    ImmutableList<JarScan> scans =
        executor.map(
            ImmutableList.copyOf(paths),
            path -> {
              try {
                return JarScan.scan(path);
              } catch (IOException e) {
                throw new UncheckedIOException("error reading " + path, e);
              }
            });
    return new LazyZipClassPath(new FileChannelPool(), scans);
  }

  /// Returns a classpath of the classes for the given release in a JDK `ct.sym` archive, or `null`
  /// if there aren't any.
  static @Nullable ClassPath bindCtSym(Path ctSym, char release) throws IOException {
    JarScan scan = JarScan.scanCtSym(ctSym, release);
    if (scan.classes.size == 0) {
      return null;
    }
    return new LazyZipClassPath(new FileChannelPool(), ImmutableList.of(scan));
  }

  private static final @Nullable String[] NO_PACKAGES = {};
  private static final int[] NO_CLASSES = {};
  private static final int LOOKUP_CACHE_SIZE = 2048;

  /// The package names and central directory offsets of some classes in a jar.
  private static final class Classes {
    /// The package name of each class, or `null` for the default package.
    @Nullable String[] packageNames = NO_PACKAGES;

    int[] cdindices = NO_CLASSES;
    int size = 0;

    void add(@Nullable String packageName, int cdindex) {
      if (size == cdindices.length) {
        int newLength = Math.max(2 * size, 16);
        packageNames = Arrays.copyOf(packageNames, newLength);
        cdindices = Arrays.copyOf(cdindices, newLength);
      }
      packageNames[size] = packageName;
      cdindices[size] = cdindex;
      size++;
    }

    void clear() {
      packageNames = NO_PACKAGES;
      cdindices = NO_CLASSES;
      size = 0;
    }
  }

  private static final Attributes.Name ORIGINAL_JAR_PATH = new Attributes.Name("Original-Jar-Path");

  /// Reads a zip entry on demand through a [FileChannelPool].
  private record PooledEntry(Zip.CentralDirectory cd, FileChannelPool pool, int cdindex)
      implements Supplier<byte[]> {
    @Override
    public byte[] get() {
      try {
        return pool.read(cd.path(), cd.fileSize(), chan -> cd.readEntry(chan, cdindex));
      } catch (IOException e) {
        throw new IOError(e);
      }
    }
  }

  private static byte[] readEntry(Zip.CentralDirectory cd, FileChannel chan, int cdindex) {
    try {
      return cd.readEntry(chan, cdindex);
    } catch (IOException e) {
      throw new IOError(e);
    }
  }

  /// The path of a classpath jar: the `Original-Jar-Path` attribute of its last manifest, if any,
  /// or else the path of the jar itself.
  static final class LazyJarPath implements Supplier<String> {
    private final Path path;
    @Nullable Supplier<byte[]> manifest;
    @LazyInit private @Nullable String resolved;

    LazyJarPath(Path path) {
      this.path = path;
    }

    @Override
    public String get() {
      String local = this.resolved;
      if (local == null) {
        this.resolved = local = resolve();
      }
      return local;
    }

    private String resolve() {
      return resolve(this.manifest);
    }

    String resolve(@Nullable Supplier<byte[]> entry) {
      if (entry != null) {
        String originalJarPath = readOriginalJarPath(entry);
        if (originalJarPath != null) {
          return originalJarPath;
        }
      }
      return path.toString();
    }

    private @Nullable String readOriginalJarPath(Supplier<byte[]> entry) {
      try {
        Manifest m = new Manifest(new ByteArrayInputStream(entry.get()));
        return (String) m.getMainAttributes().get(ORIGINAL_JAR_PATH);
      } catch (IOException e) {
        throw new UncheckedIOException("error reading manifest of " + path, e);
      }
    }
  }

  private sealed interface Jar {
    Zip.CentralDirectory cd();
  }

  /// A classpath jar.
  private record ClassPathJar(Zip.CentralDirectory cd, LazyJarPath jarPath) implements Jar {}

  /// A `ct.sym` archive, which contains the classes of each release in entries named
  /// `<releases>/<module>/<binary name>.sig`, where `<releases>` is a list of releases formatted as
  /// single characters, see [CtSymClassBinder#formatReleaseVersion].
  private record CtSymJar(Zip.CentralDirectory cd, Path path) implements Jar {}

  /// The entries of a jar that are needed to build the index.
  private static final class JarScan {
    final Jar jar;
    final Classes classes = new Classes();
    final Classes transitive = new Classes();
    final List<ModuleInfo> modules = new ArrayList<>();
    int manifestIndex = -1;

    /// The package name of the last class, which is reused for the following classes in the same
    /// package, since jar entries are usually grouped by package. It's the name of the bytes at
    /// `[lastPackageOffset, lastPackageOffset + lastPackageLength)` in the central directory.
    private @Nullable String lastPackage = null;

    private int lastPackageOffset;
    private int lastPackageLength;

    private JarScan(Jar jar) {
      this.jar = jar;
    }

    static JarScan scan(Path path) throws IOException {
      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
        LazyJarPath jarPath = new LazyJarPath(path);
        JarScan scan = new JarScan(new ClassPathJar(cd, jarPath));
        cd.forEachEntry((cdindex, buf, offset, length) ->
            scan.visit(chan, cd, jarPath, cdindex, buf, offset, length));
        return scan;
      }
    }

    static JarScan scanCtSym(Path path, char release) throws IOException {
      try (FileChannel chan = FileChannel.open(path, StandardOpenOption.READ)) {
        Zip.CentralDirectory cd = Zip.CentralDirectory.read(path, chan);
        JarScan scan = new JarScan(new CtSymJar(cd, path));
        cd.forEachEntry((cdindex, buf, offset, length) ->
            scan.visitCtSym(chan, cd, (byte) release, cdindex, buf, offset, length));
        return scan;
      }
    }

    private void visit(
        FileChannel chan,
        Zip.CentralDirectory cd,
        LazyJarPath jarPath,
        int cdindex,
        byte[] buf,
        int offset,
        int length) {
      int end = offset + length;
      if (regionEquals(buf, offset, end, manifestBytes)) {
        // If the classpath jar is a header jar, look up the name of the corresponding regular
        // jar, see LazyJarPath.
        manifestIndex = cdindex;
      } else if (startsWith(buf, offset, end, transitivePrefixBytes)) {
        if (endsWith(buf, offset, end, transitiveSuffixBytes)) {
          int start = offset + transitivePrefixBytes.length;
          int nameEnd = end - transitiveSuffixBytes.length;
          transitive.add(packageName(buf, start, nameEnd), cdindex);
        }
      } else if (endsWith(buf, offset, end, dotClassBytes)) {
        int nameEnd = end - dotClassBytes.length;
        int lastSlash = lastSlash(buf, offset, nameEnd);
        if (regionEquals(buf, lastSlash + 1, nameEnd, moduleInfoBytes)) {
          Supplier<String> scanJarPath =
              () ->
                  jarPath.resolve(
                      manifestIndex == -1 ? null : () -> readEntry(cd, chan, manifestIndex));
          modules.add(
              BytecodeBinder.bindModuleInfo(scanJarPath, () -> readEntry(cd, chan, cdindex)));
        } else {
          classes.add(packageNameAt(buf, offset, lastSlash), cdindex);
        }
      }
      // Other entries are resources, see resources().
    }

    private void visitCtSym(
        FileChannel chan,
        Zip.CentralDirectory cd,
        byte release,
        int cdindex,
        byte[] buf,
        int offset,
        int length) {
      int end = offset + length;
      if (!endsWith(buf, offset, end, dotSigBytes)) {
        return;
      }
      int releasesEnd = indexOf(buf, offset, end, (byte) '/');
      if (releasesEnd == -1 || indexOf(buf, offset, releasesEnd, release) == -1) {
        return;
      }
      if (endsWith(buf, offset, end, slashModuleInfoSigBytes)) {
        modules.add(
            BytecodeBinder.bindModuleInfo(
                jarFile(jar, cd.entryName(cdindex)), () -> readEntry(cd, chan, cdindex)));
        return;
      }
      int moduleEnd = indexOf(buf, releasesEnd + 1, end, (byte) '/');
      if (moduleEnd == -1) {
        return;
      }
      classes.add(packageName(buf, moduleEnd + 1, end - dotSigBytes.length), cdindex);
    }

    /// Returns the package name of the class whose binary name is `buf[start, end)`.
    private @Nullable String packageName(byte[] buf, int start, int end) {
      return packageNameAt(buf, start, lastSlash(buf, start, end));
    }

    /// Returns the package name `buf[start, lastSlash)`, or `null` if `lastSlash < start`.
    private @Nullable String packageNameAt(byte[] buf, int start, int lastSlash) {
      if (lastSlash < start) {
        return null;
      }
      int length = lastSlash - start;
      // The buffer is the same for every entry, see Zip.CentralDirectory.forEachEntry.
      if (lastPackage == null
          || length != lastPackageLength
          || !Arrays.equals(
              buf, start, lastSlash, buf, lastPackageOffset, lastPackageOffset + length)) {
        lastPackage = new String(buf, start, length, UTF_8);
        // Compute the hash code in the parallel scan, instead of when building the index.
        var _ = lastPackage.hashCode();
        lastPackageOffset = start;
        lastPackageLength = length;
      }
      return lastPackage;
    }
  }

  private final FileChannelPool pool;
  private final ImmutableList<Jar> jars;

  /// The default package.
  private final PackageNode root = new PackageNode(-1);

  /// The other packages by binary name.
  private final Map<String, PackageNode> packages = new HashMap<>();

  /// Direct-mapped cache for [#lookupClass]: each slot holds either a [BytecodeBoundClass] (hit) or
  /// a [ClassSymbol] (miss). Uses acquire/release semantics so [BytecodeBoundClass] instances are
  /// safely published across threads without locking.
  private final AtomicReferenceArray<@Nullable Object> lookupCache =
      new AtomicReferenceArray<>(LOOKUP_CACHE_SIZE);

  private final Env<ClassSymbol, BytecodeBoundClass> env = this::lookupClass;
  private final Env<ModuleSymbol, ModuleInfo> moduleEnv;
  private final TopLevelIndex index = new Index();
  private final Supplier<Map<String, Supplier<byte[]>>> resources =
      Suppliers.memoize(this::resources);
  private final Supplier<ImmutableList<Supplier<byte[]>>> kotlinModules =
      Suppliers.memoize(this::kotlinModulesList);

  private LazyZipClassPath(FileChannelPool pool, ImmutableList<JarScan> scans) {
    this.pool = pool;
    ImmutableList.Builder<Jar> jars = ImmutableList.builderWithExpectedSize(scans.size());
    for (JarScan scan : scans) {
      if (scan.jar instanceof ClassPathJar cpJar && scan.manifestIndex != -1) {
        cpJar.jarPath().manifest = new PooledEntry(cpJar.cd(), pool, scan.manifestIndex);
      }
      jars.add(scan.jar);
    }
    this.jars = jars.build();
    // Classes are added in the same order as when binding them eagerly: the classes of each jar,
    // then the transitive classes of each jar. Each class's position in that order is recorded,
    // to resolve collisions between classes and packages with the same name, see PackageNode.bind.
    int position = 0;
    for (int i = 0; i < scans.size(); i++) {
      position = addClasses(i, scans.get(i).classes, position);
    }
    for (int i = 0; i < scans.size(); i++) {
      position = addClasses(i, scans.get(i).transitive, position);
    }
    Map<ModuleSymbol, ModuleInfo> modules = new HashMap<>();
    for (JarScan scan : scans) {
      for (ModuleInfo module : scan.modules) {
        modules.putIfAbsent(new ModuleSymbol(module.name()), module);
      }
    }
    this.moduleEnv = new SimpleEnv<>(ImmutableMap.copyOf(modules));
  }

  private int addClasses(int jar, Classes classes, int position) {
    String packageName = null;
    PackageNode pkg = root;
    for (int i = 0; i < classes.size; i++) {
      if (!Objects.equals(classes.packageNames[i], packageName)) {
        packageName = classes.packageNames[i];
        pkg = packageName == null ? root : getOrCreatePackage(packageName, position);
      }
      pkg.addClass(jar, classes.cdindices[i], position++);
    }
    classes.clear();
    return position;
  }

  /// Returns the package with the given name, creating it and its missing ancestors for the class
  /// at the given position if necessary.
  private PackageNode getOrCreatePackage(String name, int position) {
    PackageNode pkg = packages.get(name);
    if (pkg == null) {
      pkg = new PackageNode(position);
      packages.put(name, pkg);
      int lastSlash = name.lastIndexOf('/');
      PackageNode parent =
          lastSlash == -1 ? root : getOrCreatePackage(name.substring(0, lastSlash), position);
      parent.addSubpackage(name.substring(lastSlash + 1), pkg);
    }
    return pkg;
  }

  // Knuth's golden-ratio Fibonacci hashing multiplier (floor(2^32 / phi)), with a high-to-low
  // bit fold to avoid low-bit clustering from String.hashCode() before masking.
  private static int smear(int hash) {
    int h = hash * 0x9e3779b9;
    return h ^ (h >>> 16);
  }

  private @Nullable BytecodeBoundClass lookupClass(ClassSymbol sym) {
    int slot = smear(sym.hashCode()) & (LOOKUP_CACHE_SIZE - 1);
    Object cached = lookupCache.getAcquire(slot);
    if (cached instanceof BytecodeBoundClass bound && bound.sym().equals(sym)) {
      return bound;
    }
    if (sym.equals(cached)) {
      return null;
    }
    String binaryName = sym.binaryName();
    int lastSlash = binaryName.lastIndexOf('/');
    PackageNode pkg = lastSlash == -1 ? root : packages.get(binaryName.substring(0, lastSlash));
    BytecodeBoundClass result = pkg != null && pkg.hasClasses ? pkg.bound().env().get(sym) : null;
    lookupCache.setRelease(slot, result != null ? result : sym);
    return result;
  }

  @VisibleForTesting
  boolean isPackageBound(@Nullable String packageName) {
    PackageNode pkg = packageName == null ? root : packages.get(packageName);
    return pkg != null && pkg.bound != null;
  }

  @VisibleForTesting
  int boundPackageCount() {
    int count = root.bound != null ? 1 : 0;
    for (PackageNode pkg : packages.values()) {
      if (pkg.bound != null) {
        count++;
      }
    }
    return count;
  }

  private record Bound(
      Map<ClassSymbol, BytecodeBoundClass> env, ImmutableMap<String, ClassSymbol> index) {}

  /// A package, whose classes are bound the first time they're needed.
  private final class PackageNode implements PackageScope {

    /// The position of the first class in this package or one of its subpackages.
    final int firstPosition;

    /// Direct subpackages by simple name. Empty for leaf packages until populated in the
    /// constructor via [#addSubpackage].
    Map<String, PackageNode> subpackages = ImmutableMap.of();

    /// Whether any classes were added directly to this package during construction.
    boolean hasClasses = false;

    /// The jar index, central directory offset and position of each class, until they're bound.
    private int[] classes = NO_CLASSES;

    private int size = 0;
    private volatile @Nullable Bound bound;

    PackageNode(int firstPosition) {
      this.firstPosition = firstPosition;
    }

    void addSubpackage(String name, PackageNode subpackage) {
      if (subpackages.isEmpty()) {
        subpackages = new HashMap<>();
      }
      subpackages.put(name, subpackage);
    }

    void addClass(int jar, int cdindex, int position) {
      hasClasses = true;
      if (size == classes.length) {
        classes = Arrays.copyOf(classes, Math.max(2 * size, 3 * 4));
      }
      classes[size++] = jar;
      classes[size++] = cdindex;
      classes[size++] = position;
    }

    Bound bound() {
      Bound result = bound;
      if (result == null) {
        synchronized (this) {
          result = bound;
          if (result == null) {
            bound = result = bind();
            classes = NO_CLASSES;
            size = 0;
          }
        }
      }
      return result;
    }

    private Bound bind() {
      Map<ClassSymbol, BytecodeBoundClass> env = HashMap.newHashMap(size / 3);
      ImmutableMap.Builder<String, ClassSymbol> index = ImmutableMap.builder();
      for (int i = 0; i < size; i += 3) {
        Jar jar = jars.get(classes[i]);
        int cdindex = classes[i + 1];
        String entryName = jar.cd().entryName(cdindex);
        ClassSymbol sym = new ClassSymbol(binaryName(jar, entryName));
        if (env.containsKey(sym)) {
          continue;
        }
        env.put(
            sym,
            new BytecodeBoundClass(
                sym,
                new PooledEntry(jar.cd(), pool, cdindex),
                LazyZipClassPath.this.env,
                jarFile(jar, entryName)));
        // SimpleTopLevelIndex skips a class if there is already a package with the same name, and
        // doesn't create packages with the same name as existing classes.
        String simpleName = sym.simpleName();
        PackageNode subpackage = subpackages.get(simpleName);
        if (subpackage == null || classes[i + 2] < subpackage.firstPosition) {
          index.put(simpleName, sym);
        }
      }
      return new Bound(env, index.buildOrThrow());
    }

    @Nullable ClassSymbol getClass(String simpleName) {
      return hasClasses ? bound().index().get(simpleName) : null;
    }

    @Override
    public @Nullable LookupResult lookup(LookupKey lookupKey) {
      ClassSymbol sym = getClass(lookupKey.first().value());
      return sym != null ? new LookupResult(sym, lookupKey) : null;
    }

    @Override
    public ImmutableCollection<ClassSymbol> classes() {
      return hasClasses ? bound().index().values() : ImmutableList.of();
    }
  }

  private static String binaryName(Jar jar, String entryName) {
    return switch (jar) {
      case ClassPathJar _ ->
          entryName.startsWith(TRANSITIVE_PREFIX)
              ? entryName.substring(
                  TRANSITIVE_PREFIX.length(), entryName.length() - TRANSITIVE_SUFFIX.length())
              : entryName.substring(0, entryName.length() - ".class".length());
      case CtSymJar _ -> {
        // Skip the releases and the module, see JarScan.visitCtSym.
        int moduleEnd = entryName.indexOf('/', entryName.indexOf('/') + 1);
        yield entryName.substring(moduleEnd + 1, entryName.length() - ".sig".length());
      }
    };
  }

  private static Supplier<String> jarFile(Jar jar, String entryName) {
    return switch (jar) {
      case ClassPathJar j -> j.jarPath();
      case CtSymJar j -> () -> j.path() + "!" + entryName;
    };
  }

  private final class Index implements TopLevelIndex {

    private final Scope scope = this::lookup;

    private @Nullable LookupResult lookup(LookupKey lookupKey) {
      PackageNode pkg = root;
      ImmutableList<Ident> names = lookupKey.simpleNames();
      for (int i = 0, n = names.size(); i < n; i++) {
        String name = names.get(i).value();
        ClassSymbol sym = pkg.getClass(name);
        if (sym != null) {
          return new LookupResult(sym, i + 1 < n ? names.subList(i + 1, n) : ImmutableList.of());
        }
        pkg = pkg.subpackages.get(name);
        if (pkg == null) {
          return null;
        }
      }
      return null;
    }

    @Override
    public Scope scope() {
      return scope;
    }

    @Override
    public @Nullable PackageScope lookupPackage(Iterable<String> packageName) {
      PackageNode pkg = root;
      for (String name : packageName) {
        if (name.isEmpty()) {
          throw new IllegalArgumentException("Empty package name");
        }
        PackageNode next = pkg.subpackages.get(name);
        if (next == null || pkg.getClass(name) != null) {
          return null;
        }
        pkg = next;
      }
      return pkg;
    }
  }

  private Map<String, Supplier<byte[]>> resources() {
    Map<String, Supplier<byte[]>> resources = new HashMap<>();
    for (Jar jar : jars) {
      if (!(jar instanceof ClassPathJar)) {
        continue;
      }
      try {
        jar.cd()
            .forEachEntry((cdindex, buf, offset, length) -> {
              int end = offset + length;
              if (!regionEquals(buf, offset, end, manifestBytes)
                  && !startsWith(buf, offset, end, transitivePrefixBytes)
                  && !endsWith(buf, offset, end, dotClassBytes)) {
                resources.put(
                    new String(buf, offset, length, UTF_8),
                    new PooledEntry(jar.cd(), pool, cdindex));
              }
            });
      } catch (IOException e) {
        throw new IOError(e);
      }
    }
    return resources;
  }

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

  private ImmutableList<Supplier<byte[]>> kotlinModulesList() {
    ImmutableList.Builder<Supplier<byte[]>> result = ImmutableList.builder();
    for (Jar jar : jars) {
      if (!(jar instanceof ClassPathJar)) {
        continue;
      }
      try {
        jar.cd()
            .forEachEntry((cdindex, buf, offset, length) -> {
              int end = offset + length;
              if (startsWith(buf, offset, end, metaInfBytes)
                  && endsWith(buf, offset, end, kotlinModuleBytes)
                  && indexOf(buf, offset + metaInfBytes.length, end, (byte) '/') == -1) {
                result.add(new PooledEntry(jar.cd(), pool, cdindex));
              }
            });
      } catch (IOException e) {
        throw new IOError(e);
      }
    }
    return result.build();
  }

  @Override
  public @Nullable Supplier<byte[]> resource(String path) {
    return resources.get().get(path);
  }

  @Override
  public ImmutableList<Supplier<byte[]>> kotlinModules() {
    return kotlinModules.get();
  }

  @Override
  public void close() throws IOException {
    pool.close();
  }

  /// Returns the index of the last `'/'` in `buf[start, end)`, or `start - 1`.
  private static int lastSlash(byte[] buf, int start, int end) {
    int i = end - 1;
    while (i >= start && buf[i] != '/') {
      i--;
    }
    return i;
  }

  /// Returns the index of the first `b` in `buf[start, end)`, or `-1`.
  private static int indexOf(byte[] buf, int start, int end, byte b) {
    for (int i = start; i < end; i++) {
      if (buf[i] == b) {
        return i;
      }
    }
    return -1;
  }

  private static boolean regionEquals(byte[] buf, int start, int end, byte[] bytes) {
    return Arrays.equals(buf, start, end, bytes, 0, bytes.length);
  }

  private static boolean startsWith(byte[] buf, int start, int end, byte[] prefix) {
    return end - start >= prefix.length && regionEquals(buf, start, start + prefix.length, prefix);
  }

  private static boolean endsWith(byte[] buf, int start, int end, byte[] suffix) {
    return end - start >= suffix.length && regionEquals(buf, end - suffix.length, end, suffix);
  }
}
