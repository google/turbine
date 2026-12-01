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

package com.google.turbine.parse;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.truth.Expect;
import com.google.turbine.model.TurbineJavadoc;
import com.google.turbine.tree.Tree;
import com.google.turbine.tree.Tree.MethDecl;
import com.google.turbine.tree.Tree.TyDecl;
import com.google.turbine.tree.Tree.VarDecl;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class CommentParserTest {

  @Rule public final Expect expect = Expect.create();

  @Test
  public void comments() {
    String source =
        """
        package p;
        /** hello world */
        class Test {
          /**
           * This is
           * class A
           */
          class A {
            /** This is a method */
            void f() {}
            /** This is a field */
            int g;
          }
          /* This is not javadoc */
          class B {}
          /**
           * This is
           * class C
           */
          class C {}
          /** This is an enum. */
          enum E {
            /** This is H. */
            H,
            /** This is I. */
            I
          }
        }
        """;
    Tree.CompUnit unit = Parser.parse(source);
    TyDecl decl = getOnlyElement(unit.decls());
    assertThat(decl.javadoc().value()).isEqualTo(" hello world ");
    ImmutableList<TyDecl> documented =
        decl.members().stream()
            .map(TyDecl.class::cast)
            .filter(c -> c.javadoc() != null)
            .collect(toImmutableList());
    assertThat(
            documented.stream()
                .collect(toImmutableMap(c -> c.name().value(), c -> c.javadoc().value())))
        .containsExactly(
            "A",
            """

               * This is
               * class A
               \
            """,
            "C",
            """

               * This is
               * class C
               \
            """,
            "E",
            " This is an enum. ");
    assertThat(
            documented.stream()
                .collect(toImmutableMap(c -> c.name().value(), c -> c.javadoc().docComment())))
        .containsExactly(
            "A",
            """
             This is
             class A
            """,
            "C",
            """
             This is
             class C
            """,
            "E",
            " This is an enum. ");
    TyDecl a = (TyDecl) decl.members().getFirst();
    MethDecl f = (MethDecl) a.members().getFirst();
    assertThat(f.javadoc().value()).isEqualTo(" This is a method ");
    VarDecl g = (VarDecl) a.members().get(1);
    assertThat(g.javadoc().value()).isEqualTo(" This is a field ");
    TyDecl e = (TyDecl) decl.members().get(3);
    VarDecl h = (VarDecl) e.members().getFirst();
    assertThat(h.javadoc().value()).isEqualTo(" This is H. ");
    VarDecl i = (VarDecl) e.members().get(1);
    assertThat(i.javadoc().value()).isEqualTo(" This is I. ");
    for (TyDecl t : documented) {
      TurbineJavadoc javadoc = t.javadoc();
      int position = javadoc.startPosition();
      int endIndex = javadoc.endPosition();
      String actual = source.substring(position, endIndex + "*".length());
      String expected = "/**" + javadoc.value() + "*/";
      expect.that(actual).isEqualTo(expected);
    }
  }

  @Test
  public void multiVariable() {
    String source =
        """
        class Test {
          /** multivariable */
          int x, y;
        }
        """;
    Tree.CompUnit unit = Parser.parse(source);
    TyDecl decl = getOnlyElement(unit.decls());
    ImmutableMap<String, String> javadoc =
        decl.members().stream()
            .filter(m -> m.kind() == Tree.Kind.VAR_DECL)
            .map(m -> (VarDecl) m)
            .collect(toImmutableMap(m -> m.name().value(), m -> m.javadoc().value()));
    assertThat(javadoc).containsExactly("x", " multivariable ", "y", " multivariable ");
  }

  @Test
  public void dropComments() {
    String source =
        """
        package p;
        class Test {
          Runnable r = new Runnable() {
            /** Foo */
            public void run() {}
          };

          public void f() {}

          private static void helper() {
            /** Bar */
            class Local {}
          }

          public void g() {}
        }
        """;
    Tree.CompUnit unit = Parser.parse(source);
    TyDecl decl = getOnlyElement(unit.decls());
    ImmutableMap<String, Tree.MethDecl> methods =
        decl.members().stream()
            .filter(m -> m.kind() == Tree.Kind.METH_DECL)
            .map(m -> (MethDecl) m)
            .collect(toImmutableMap(m -> m.name().value(), m -> m));
    assertThat(methods.get("f").javadoc()).isNull();
    assertThat(methods.get("g").javadoc()).isNull();
  }

  @Test
  public void extraSemi() {
    String source =
        """
        class Test {
          int x;;

          /** y */
          int y;
        }
        """;
    Tree.CompUnit unit = Parser.parse(source);
    TyDecl decl = getOnlyElement(unit.decls());
    ImmutableMap<String, String> javadoc =
        decl.members().stream()
            .filter(m -> m.kind() == Tree.Kind.VAR_DECL)
            .map(m -> (VarDecl) m)
            .filter(m -> m.javadoc() != null)
            .collect(toImmutableMap(m -> m.name().value(), m -> m.javadoc().value()));
    assertThat(javadoc).containsExactly("y", " y ");
  }

  @Test
  public void enumConstant() {
    String source =
        """
        enum E {
          /** ONE */
          ONE,
          /** TWO */
          @Deprecated
          TWO
        }
        """;
    Tree.CompUnit unit = Parser.parse(source);
    TyDecl decl = getOnlyElement(unit.decls());
    ImmutableMap<String, String> javadoc =
        decl.members().stream()
            .filter(m -> m.kind() == Tree.Kind.VAR_DECL)
            .map(m -> (VarDecl) m)
            .filter(m -> m.javadoc() != null)
            .collect(toImmutableMap(m -> m.name().value(), m -> m.javadoc().docComment().trim()));
    assertThat(javadoc).containsExactly("ONE", "ONE", "TWO", "TWO");
  }

  @Test
  public void packagePosition() {
    String source =
        """
        /* header comment */
        package /* package */ packagefoo.bar;
        class Test {}
        """;
    Tree.CompUnit unit = Parser.parse(source);
    Tree.PkgDecl pkg = unit.pkg().orElseThrow();
    assertThat(source.substring(0, pkg.position())).isEqualTo("/* header comment */\n");
    assertThat(source.substring(pkg.position()))
        .startsWith("package /* package */ packagefoo.bar;");
    assertThat(source.substring(pkg.name().getFirst().position())).startsWith("packagefoo.bar;");

    String annotated =
        """
        /* header comment */
        @Deprecated
        package foo.bar;
        """;
    Tree.PkgDecl annotatedPkg = Parser.parse(annotated).pkg().orElseThrow();
    assertThat(annotated.substring(annotatedPkg.annos().getFirst().position()))
        .startsWith("@Deprecated");
    assertThat(annotated.substring(annotatedPkg.position())).startsWith("package foo.bar;");
  }

  @Test
  public void markdownJavadocLineEndings() {
    String template =
        """
        package p;
        /// Line 1
        ///
        /// Line 2
        class Test {
          /// Method 1
          ///   Method 2
          void f() {}
        }
        """;
    for (String lineEnding : new String[] {"\n", "\r\n", "\r"}) {
      String source = template.replace("\n", lineEnding);
      Tree.CompUnit unit = Parser.parse(source);
      TyDecl decl = getOnlyElement(unit.decls());
      TurbineJavadoc classJavadoc = decl.javadoc();
      expect
          .that(classJavadoc.value())
          .isEqualTo("/// Line 1" + lineEnding + "///" + lineEnding + "/// Line 2");
      expect
          .that(source.substring(classJavadoc.startPosition(), classJavadoc.endPosition()))
          .isEqualTo(classJavadoc.value());
      expect.that(classJavadoc.docComment()).isEqualTo("Line 1\n\nLine 2");

      MethDecl f = (MethDecl) getOnlyElement(decl.members());
      TurbineJavadoc methodJavadoc = f.javadoc();
      expect
          .that(methodJavadoc.value())
          .isEqualTo("/// Method 1" + lineEnding + "  ///   Method 2");
      expect
          .that(source.substring(methodJavadoc.startPosition(), methodJavadoc.endPosition()))
          .isEqualTo(methodJavadoc.value());
      expect.that(methodJavadoc.docComment()).isEqualTo("Method 1\n  Method 2");
    }
  }

  @Test
  public void traditionalJavadocLineEndings() {
    String template =
        """
        package p;
        /**
         * Line 1
         * Line 2
         */
        class Test {}
        """;
    for (String lineEnding : new String[] {"\n", "\r\n", "\r"}) {
      String source = template.replace("\n", lineEnding);
      Tree.CompUnit unit = Parser.parse(source);
      TyDecl decl = getOnlyElement(unit.decls());
      expect.that(decl.javadoc().docComment()).isEqualTo(" Line 1\n Line 2\n");
    }
  }
}
