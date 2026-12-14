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

package com.google.turbine.deps;

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.truth.Truth.assertThat;
import static com.google.turbine.testing.TestBinder.bind;

import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.turbine.binder.Binder.BindingRequest;
import com.google.turbine.binder.Binder.BindingResult;
import com.google.turbine.binder.ClassPath;
import com.google.turbine.binder.ClassPathBinder;
import com.google.turbine.binder.bound.TypeBoundClass.FieldInfo;
import com.google.turbine.binder.bound.TypeBoundClass.MethodInfo;
import com.google.turbine.binder.bytecode.BytecodeBoundClass;
import com.google.turbine.binder.sym.ClassSymbol;
import com.google.turbine.diag.SourceFile;
import com.google.turbine.lower.IntegrationTestSupport;
import com.google.turbine.lower.Lower;
import com.google.turbine.lower.Lower.Lowered;
import com.google.turbine.options.LowerOptions;
import com.google.turbine.parallel.TurbineExecutor;
import com.google.turbine.parse.Parser;
import com.google.turbine.proto.DepsProto;
import com.google.turbine.testing.TestClassPaths;
import com.google.turbine.tree.Tree.CompUnit;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DependenciesTest {

  @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

  class LibraryBuilder {
    final Map<String, String> sources = new LinkedHashMap<>();
    private ImmutableList<Path> classpath = ImmutableList.of();

    LibraryBuilder addSourceLines(String path, String... lines) {
      sources.put(path, Joiner.on('\n').join(lines));
      return this;
    }

    LibraryBuilder setClasspath(Path... classpath) {
      this.classpath = ImmutableList.copyOf(classpath);
      return this;
    }

    Path compileToJar(String path) throws Exception {
      Path lib = temporaryFolder.newFile(path).toPath();
      Map<String, byte[]> classes = IntegrationTestSupport.runJavac(sources, classpath);
      try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(lib))) {
        for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
          jos.putNextEntry(new JarEntry(entry.getKey() + ".class"));
          jos.write(entry.getValue());
        }
      }
      return lib;
    }
  }

  static class DepsBuilder {
    List<Path> classpath;
    ImmutableList.Builder<CompUnit> units = ImmutableList.builder();

    DepsBuilder setClasspath(Path... classpath) {
      this.classpath = ImmutableList.copyOf(classpath);
      return this;
    }

    DepsBuilder addSourceLines(String path, String... lines) {
      units.add(Parser.parse(new SourceFile(path, Joiner.on('\n').join(lines))));
      return this;
    }

    DepsProto.Dependencies run() throws IOException {
      return run(TurbineExecutor.direct());
    }

    DepsProto.Dependencies run(TurbineExecutor executor) throws IOException {
      try (ClassPath cp = ClassPathBinder.bindClasspath(executor, classpath)) {
        BindingResult bound =
            bind(
                BindingRequest.builder()
                    .units(units.build())
                    .classpath(cp)
                    .bootclasspath(TestClassPaths.TURBINE_BOOTCLASSPATH)
                    .build());

        Lowered lowered =
            Lower.lowerAll(
                executor,
                LowerOptions.createDefault(),
                bound.units(),
                bound.modules(),
                bound.classPathEnv(),
                /* trimOutput= */ false);

        return Dependencies.collectDeps(
            executor,
            Optional.of("//test"),
            TestClassPaths.TURBINE_BOOTCLASSPATH,
            bound,
            lowered.symbols());
      }
    }
  }

  private Map<Path, DepsProto.Dependency.Kind> depsMap(DepsProto.Dependencies deps) {
    return deps.getDependencyList().stream()
        .collect(toImmutableMap(d -> Path.of(d.getPath()), DepsProto.Dependency::getKind));
  }

  @Test
  public void simple() throws Exception {
    Path liba =
        new LibraryBuilder().addSourceLines("A.java", "class A {}").compileToJar("liba.jar");
    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(liba)
            .addSourceLines("Test.java", "class Test extends A {}")
            .run();

    assertThat(depsMap(deps)).containsExactly(liba, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void excluded() throws Exception {
    Path liba =
        new LibraryBuilder()
            .addSourceLines(
                "A.java", //
                "class A {}")
            .compileToJar("liba.jar");
    Path libb =
        new LibraryBuilder()
            .setClasspath(liba)
            .addSourceLines(
                "B.java", //
                "class B {",
                "  public static final A a = new A();",
                "}")
            .compileToJar("libb.jar");
    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(liba, libb)
            .addSourceLines("Test.java", "class Test extends B {}")
            .run();

    assertThat(depsMap(deps)).containsExactly(libb, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void transitive() throws Exception {
    Path liba =
        new LibraryBuilder()
            .addSourceLines(
                "A.java", //
                "class A {",
                "  public static final class Y {}",
                "}")
            .compileToJar("liba.jar");
    Path libb =
        new LibraryBuilder()
            .setClasspath(liba)
            .addSourceLines("B.java", "class B extends A {}")
            .compileToJar("libb.jar");
    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(liba, libb)
            .addSourceLines(
                "Test.java", //
                "class Test extends B {",
                "  public static class X extends Y {}",
                "}")
            .run();
    assertThat(depsMap(deps))
        .containsExactly(
            libb, DepsProto.Dependency.Kind.EXPLICIT, liba, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void closure() throws Exception {
    Path libi =
        new LibraryBuilder()
            .addSourceLines(
                "i/I.java",
                "package i;", //
                "public interface I {}")
            .compileToJar("libi.jar");
    Path liba =
        new LibraryBuilder()
            .setClasspath(libi)
            .addSourceLines(
                "a/A.java", //
                "package a;",
                "import i.I;",
                "public class A implements I {}")
            .compileToJar("liba.jar");
    Path libb =
        new LibraryBuilder()
            .setClasspath(liba, libi)
            .addSourceLines(
                "b/B.java", //
                "package b;",
                "import a.A;",
                "public class B extends A {}")
            .compileToJar("libb.jar");
    {
      DepsProto.Dependencies deps =
          new DepsBuilder()
              .setClasspath(liba, libb, libi)
              .addSourceLines(
                  "Test.java", //
                  "import b.B;",
                  "class Test extends B {}")
              .run();
      assertThat(depsMap(deps))
          .containsExactly(
              libi,
              DepsProto.Dependency.Kind.EXPLICIT,
              libb,
              DepsProto.Dependency.Kind.EXPLICIT,
              liba,
              DepsProto.Dependency.Kind.EXPLICIT);
    }
    {
      // partial classpath
      DepsProto.Dependencies deps =
          new DepsBuilder()
              .setClasspath(liba, libb)
              .addSourceLines(
                  "Test.java", //
                  "import b.B;",
                  "class Test extends B {}")
              .run();
      assertThat(depsMap(deps))
          .containsExactly(
              libb, DepsProto.Dependency.Kind.EXPLICIT, liba, DepsProto.Dependency.Kind.EXPLICIT);
    }
  }

  @Test
  public void unreducedClasspathTest() throws IOException {
    ImmutableList<String> classpath =
        ImmutableList.of(
            "a.jar", "b.jar", "c.jar", "d.jar", "e.jar", "f.jar", "g.jar", "h.jar", "i.jar",
            "j.jar");
    ImmutableSet<String> directJars = ImmutableSet.of();
    ImmutableList<String> depsArtifacts = ImmutableList.of();
    assertThat(Dependencies.reduceClasspath(classpath, directJars, depsArtifacts))
        .containsExactlyElementsIn(classpath);
  }

  @Test
  public void reducedClasspathTest() throws IOException {
    Path cdeps = temporaryFolder.newFile("c.jdeps").toPath();
    Path ddeps = temporaryFolder.newFile("d.jdeps").toPath();
    Path gdeps = temporaryFolder.newFile("g.jdeps").toPath();
    ImmutableList<String> classpath =
        ImmutableList.of(
            "a.jar", "b.jar", "c.jar", "d.jar", "e.jar", "f.jar", "g.jar", "h.jar", "i.jar",
            "j.jar");
    ImmutableSet<String> directJars = ImmutableSet.of("c.jar", "d.jar", "g.jar");
    ImmutableList<String> depsArtifacts =
        ImmutableList.of(cdeps.toString(), ddeps.toString(), gdeps.toString());
    writeDeps(
        cdeps,
        ImmutableMap.of(
            "b.jar", DepsProto.Dependency.Kind.EXPLICIT,
            "e.jar", DepsProto.Dependency.Kind.EXPLICIT));
    writeDeps(
        ddeps,
        ImmutableMap.of(
            "f.jar", DepsProto.Dependency.Kind.UNUSED,
            "j.jar", DepsProto.Dependency.Kind.UNUSED));
    writeDeps(gdeps, ImmutableMap.of("i.jar", DepsProto.Dependency.Kind.IMPLICIT));
    assertThat(Dependencies.reduceClasspath(classpath, directJars, depsArtifacts))
        .containsExactly("b.jar", "c.jar", "d.jar", "e.jar", "g.jar", "i.jar")
        .inOrder();
  }

  @Test
  public void packageInfo() throws Exception {
    Path libpackageInfo =
        new LibraryBuilder()
            .addSourceLines(
                "p/Anno.java",
                "package p;",
                "import java.lang.annotation.Retention;",
                "import static java.lang.annotation.RetentionPolicy.RUNTIME;",
                "@Retention(RUNTIME)",
                "@interface Anno {}")
            .addSourceLines(
                "p/package-info.java", //
                "@Anno",
                "package p;")
            .compileToJar("libpackage-info.jar");
    Path libp =
        new LibraryBuilder()
            .setClasspath(libpackageInfo)
            .addSourceLines(
                "p/P.java", //
                "package p;",
                "public class P {}")
            .compileToJar("libp.jar");
    {
      DepsProto.Dependencies deps =
          new DepsBuilder()
              .setClasspath(libp, libpackageInfo)
              .addSourceLines(
                  "Test.java", //
                  "import p.P;",
                  "class Test {",
                  "  P p;",
                  "}")
              .run();
      assertThat(depsMap(deps))
          .containsExactly(
              libpackageInfo,
              DepsProto.Dependency.Kind.EXPLICIT,
              libp,
              DepsProto.Dependency.Kind.EXPLICIT);
    }
  }

  @Test
  public void annotations_recursive() throws Exception {
    Path libA = libA();
    Path libB = libB();

    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(libA, libB)
            .addSourceLines(
                "Test.java", //
                "import a.A;",
                "import b.B;",
                "@A(B.class)",
                "class Test {",
                "}")
            .run();
    assertThat(depsMap(deps))
        .containsExactly(
            libA, DepsProto.Dependency.Kind.EXPLICIT, libB, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void annotations_field() throws Exception {
    Path libA = libA();
    Path libB = libB();
    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(libA, libB)
            .addSourceLines(
                "Test.java", //
                "import a.A;",
                "import b.B;",
                "class Test {",
                "  @A(B.class)",
                "  int x;",
                "}")
            .run();
    assertThat(depsMap(deps))
        .containsExactly(
            libA, DepsProto.Dependency.Kind.EXPLICIT, libB, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void annotations_method() throws Exception {
    Path libA = libA();
    Path libB = libB();
    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(libA, libB)
            .addSourceLines(
                "Test.java", //
                "import a.A;",
                "import b.B;",
                "class Test {",
                "  @A(B.class)",
                "  void f() {}",
                "}")
            .run();
    assertThat(depsMap(deps))
        .containsExactly(
            libA, DepsProto.Dependency.Kind.EXPLICIT, libB, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void classpathMemberAnnotations() throws Exception {
    Path libEnum =
        new LibraryBuilder()
            .addSourceLines(
                "e/E.java",
                """
                package e;
                public enum E { V }
                """)
            .compileToJar("libe.jar");
    Path libFieldTarget =
        new LibraryBuilder()
            .addSourceLines(
                "f/F.java",
                """
                package f;
                public class F {}
                """)
            .compileToJar("libf.jar");
    Path libNestedTarget =
        new LibraryBuilder()
            .addSourceLines(
                "n/N.java",
                """
                package n;
                public class N {}
                """)
            .compileToJar("libn.jar");
    Path libAnnos =
        new LibraryBuilder()
            .setClasspath(libEnum)
            .addSourceLines(
                "annos/Annos.java",
                """
                package annos;
                import e.E;
                import java.lang.annotation.Retention;
                import static java.lang.annotation.RetentionPolicy.RUNTIME;
                public class Annos {
                  @Retention(RUNTIME)
                  public @interface OnClass { E value(); }
                  @Retention(RUNTIME)
                  public @interface OnField { Class<?>[] value(); }
                  @Retention(RUNTIME)
                  public @interface Nested { Class<?> value(); }
                  @Retention(RUNTIME)
                  public @interface OnMethod { Nested[] value(); }
                }
                """)
            .compileToJar("libannos.jar");
    Path libBase =
        new LibraryBuilder()
            .setClasspath(libEnum, libFieldTarget, libNestedTarget, libAnnos)
            .addSourceLines(
                "base/Base.java",
                """
                package base;
                import annos.Annos.Nested;
                import annos.Annos.OnClass;
                import annos.Annos.OnField;
                import annos.Annos.OnMethod;
                import e.E;
                import f.F;
                import n.N;
                @OnClass(E.V)
                public class Base {
                  @OnField({F.class, int.class, String[].class})
                  public int field;
                  @OnMethod({@Nested(N.class)})
                  public void method() {}
                }
                """)
            .compileToJar("libbase.jar");

    DepsProto.Dependencies deps =
        new DepsBuilder()
            .setClasspath(libEnum, libFieldTarget, libNestedTarget, libAnnos, libBase)
            .addSourceLines(
                "Test.java",
                """
                import base.Base;
                class Test {
                  Base b;
                }
                """)
            .run();

    assertThat(depsMap(deps))
        .containsExactly(
            libBase, DepsProto.Dependency.Kind.EXPLICIT,
            libAnnos, DepsProto.Dependency.Kind.EXPLICIT,
            libEnum, DepsProto.Dependency.Kind.EXPLICIT,
            libFieldTarget, DepsProto.Dependency.Kind.EXPLICIT,
            libNestedTarget, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void parallelMatchesSequential() throws Exception {
    Path libA = libA();
    Path libB = libB();
    Path libSuper =
        new LibraryBuilder()
            .addSourceLines(
                "s/Super.java",
                """
                package s;
                public class Super {}
                """)
            .compileToJar("libsuper.jar");
    Path libMid =
        new LibraryBuilder()
            .setClasspath(libSuper)
            .addSourceLines(
                "m/Mid.java",
                """
                package m;
                import s.Super;
                public class Mid extends Super {}
                """)
            .compileToJar("libmid.jar");

    DepsBuilder builder = new DepsBuilder().setClasspath(libA, libB, libSuper, libMid);
    for (int i = 0; i < 30; i++) {
      var _ =
          builder.addSourceLines(
              "p/T" + i + ".java",
              "package p;",
              "import a.A;",
              "import b.B;",
              "import m.Mid;",
              "@A(B.class)",
              "public class T" + i + " extends Mid {}");
    }

    DepsProto.Dependencies sequential = builder.run(TurbineExecutor.direct());
    DepsProto.Dependencies parallel;
    try (TurbineExecutor executor =
        TurbineExecutor.create(/* parallelism= */ 4, /* minThreshold= */ 2)) {
      parallel = builder.run(executor);
    }

    assertThat(parallel).isEqualTo(sequential);
    assertThat(depsMap(parallel))
        .containsExactly(
            libA, DepsProto.Dependency.Kind.EXPLICIT,
            libB, DepsProto.Dependency.Kind.EXPLICIT,
            libMid, DepsProto.Dependency.Kind.EXPLICIT,
            libSuper, DepsProto.Dependency.Kind.EXPLICIT);
  }

  @Test
  public void parallelMatchesSequential_annotationSymbolAlsoSupertypeAcrossChunks()
      throws Exception {
    Path libQ =
        new LibraryBuilder()
            .addSourceLines(
                "q/Q.java",
                """
                package q;
                public class Q {}
                """)
            .compileToJar("libq.jar");
    Path libZ =
        new LibraryBuilder()
            .setClasspath(libQ)
            .addSourceLines(
                "z/Z.java",
                """
                package z;
                import q.Q;
                public class Z extends Q {}
                """)
            .compileToJar("libz.jar");
    Path libAnno =
        new LibraryBuilder()
            .addSourceLines(
                "an/Anno.java",
                """
                package an;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface Anno {
                  Class<?> value();
                }
                """)
            .compileToJar("libanno.jar");
    Path libX =
        new LibraryBuilder()
            .setClasspath(libAnno, libZ)
            .addSourceLines(
                "x/X.java",
                """
                package x;
                import an.Anno;
                import z.Z;
                @Anno(Z.class)
                public class X {}
                """)
            .compileToJar("libx.jar");
    Path libW =
        new LibraryBuilder()
            .setClasspath(libZ, libQ)
            .addSourceLines(
                "w/W.java",
                """
                package w;
                import z.Z;
                public class W extends Z {}
                """)
            .compileToJar("libw.jar");

    DepsBuilder builder =
        new DepsBuilder()
            .setClasspath(libQ, libZ, libAnno, libX, libW)
            .addSourceLines(
                "p/T1.java",
                """
                package p;
                import x.X;
                public class T1 extends X {}
                """)
            .addSourceLines(
                "p/T2.java",
                """
                package p;
                import w.W;
                public class T2 extends W {}
                """);

    DepsProto.Dependencies sequential = builder.run(TurbineExecutor.direct());
    DepsProto.Dependencies parallel;
    try (TurbineExecutor executor =
        TurbineExecutor.create(/* parallelism= */ 4, /* minThreshold= */ 1)) {
      parallel = builder.run(executor);
    }

    assertThat(parallel).isEqualTo(sequential);
    // Z enters closure via @Anno(Z.class) on X before W's supertype walk reaches Z, so
    // addSuperTypes
    // prunes at Z and does not visit Q. This test pins parity with the sequential walk.
    assertThat(depsMap(parallel)).doesNotContainKey(libQ);
    assertThat(depsMap(parallel))
        .containsExactly(
            libX, DepsProto.Dependency.Kind.EXPLICIT,
            libW, DepsProto.Dependency.Kind.EXPLICIT,
            libAnno, DepsProto.Dependency.Kind.EXPLICIT,
            libZ, DepsProto.Dependency.Kind.EXPLICIT)
        .inOrder();
  }

  @Test
  public void collectAnnotationSymbolsMatchesBoundWalk() throws Exception {
    Path lib =
        new LibraryBuilder()
            .addSourceLines(
                "p/Outer.java",
                """
                package p;
                public class Outer {
                  public static class Inner {}
                  public enum NestedEnum { A }
                }
                """)
            .addSourceLines(
                "p/Annos.java",
                """
                package p;
                import java.lang.annotation.Retention;
                import static java.lang.annotation.RetentionPolicy.CLASS;
                import static java.lang.annotation.RetentionPolicy.RUNTIME;
                public class Annos {
                  @Retention(RUNTIME)
                  public @interface RuntimeAnno {
                    Class<?>[] classes();
                    Outer.NestedEnum e();
                  }
                  @Retention(CLASS)
                  public @interface ClassRetentionAnno {
                    Nested[] value();
                  }
                  @Retention(CLASS)
                  public @interface Nested {
                    Class<?> value();
                  }
                }
                """)
            .addSourceLines(
                "p/Target.java",
                """
                package p;
                import p.Annos.ClassRetentionAnno;
                import p.Annos.Nested;
                import p.Annos.RuntimeAnno;
                @RuntimeAnno(
                    classes = {Outer.Inner.class, int.class, void.class, String[].class, int[].class},
                    e = Outer.NestedEnum.A)
                @ClassRetentionAnno({@Nested(Outer.Inner.class), @Nested(void.class)})
                public class Target {
                  @ClassRetentionAnno({@Nested(Outer.class)})
                  public int field;
                  @RuntimeAnno(classes = {Outer.class}, e = Outer.NestedEnum.A)
                  public void method() {}
                }
                """)
            .compileToJar("libparity.jar");

    try (ClassPath cp =
        ClassPathBinder.bindClasspath(TurbineExecutor.direct(), ImmutableList.of(lib))) {
      BytecodeBoundClass bound = cp.env().getNonNull(new ClassSymbol("p/Target"));
      List<ClassSymbol> fast = new ArrayList<>();
      bound.collectAnnotationSymbols(fast);

      List<ClassSymbol> slow = new ArrayList<>();
      Dependencies.addAnnotations(slow, bound.annotations());
      for (MethodInfo m : bound.methods()) {
        Dependencies.addAnnotations(slow, m.annotations());
      }
      for (FieldInfo f : bound.fields()) {
        Dependencies.addAnnotations(slow, f.annotations());
      }

      assertThat(fast).containsExactlyElementsIn(slow).inOrder();
    }
  }

  private Path libB() throws Exception {
    return new LibraryBuilder()
        .addSourceLines(
            "b/B.java",
            "package b;",
            "import java.lang.annotation.Retention;",
            "import static java.lang.annotation.RetentionPolicy.RUNTIME;",
            "@Retention(RUNTIME)",
            "public @interface B {",
            "}")
        .compileToJar("libb.jar");
  }

  private Path libA() throws Exception {
    return new LibraryBuilder()
        .addSourceLines(
            "a/A.java",
            "package a;",
            "import java.lang.annotation.Retention;",
            "import static java.lang.annotation.RetentionPolicy.RUNTIME;",
            "@Retention(RUNTIME)",
            "public @interface A {",
            "  Class<?> value() default Object.class;",
            "}")
        .compileToJar("liba.jar");
  }

  void writeDeps(Path path, ImmutableMap<String, DepsProto.Dependency.Kind> deps)
      throws IOException {
    DepsProto.Dependencies.Builder builder =
        DepsProto.Dependencies.newBuilder().setSuccess(true).setRuleLabel("//test");
    for (Map.Entry<String, DepsProto.Dependency.Kind> e : deps.entrySet()) {
      builder.addDependency(
          DepsProto.Dependency.newBuilder().setPath(e.getKey()).setKind(e.getValue()));
    }
    try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(path))) {
      builder.build().writeTo(os);
    }
  }
}
