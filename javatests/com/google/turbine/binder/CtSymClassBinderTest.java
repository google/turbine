/*
 * Copyright 2020 Google Inc. All Rights Reserved.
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

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.turbine.binder.bound.ModuleInfo;
import com.google.turbine.binder.bytecode.BytecodeBoundClass;
import com.google.turbine.binder.lookup.LookupKey;
import com.google.turbine.binder.lookup.PackageScope;
import com.google.turbine.binder.sym.ClassSymbol;
import com.google.turbine.binder.sym.ModuleSymbol;
import com.google.turbine.tree.Tree.Ident;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

@RunWith(JUnit4.class)
public class CtSymClassBinderTest {

  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void formatReleaseVersion() {
    ImmutableList.of(5, 6, 7, 8, 9)
        .forEach(
            x ->
                assertThat(Character.toString(CtSymClassBinder.formatReleaseVersion(x)))
                    .isEqualTo(String.valueOf(x)));
    ImmutableMap.of(
            10, 'A',
            11, 'B',
            12, 'C',
            35, 'Z')
        .forEach((k, v) -> assertThat(CtSymClassBinder.formatReleaseVersion(k)).isEqualTo(v));
    ImmutableList.of(4, 36)
        .forEach(
            x ->
                assertThrows(
                    Integer.toString(x),
                    IllegalArgumentException.class,
                    () -> CtSymClassBinder.formatReleaseVersion(x)));
  }

  @Test
  public void bindSyntheticCtSym() throws IOException {
    Path ctSym = temp.newFile("ct.sym").toPath();
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(ctSym))) {
      writeEntry(out, "789A/java.base/java/lang/Object.sig", classFile("java/lang/Object"));
      writeEntry(out, "89A/java.base/java/util/List.sig", classFile("java/util/List"));
      writeEntry(out, "9A/java.xml/javax/xml/Parser.sig", classFile("javax/xml/Parser"));
      writeEntry(out, "9A/java.base/module-info.sig", moduleInfo("java.base"));
      writeEntry(out, "9A/java.base/other.txt", "ignored".getBytes(UTF_8));
      writeEntry(out, "toplevel.sig", classFile("toplevel"));
      writeEntry(out, "9A/Foo.sig", classFile("Foo"));
      writeEntry(out, "9/jdk8A/p8A/Hidden.sig", classFile("p8A/Hidden"));
      writeEntry(out, "C/java.base/module-info.sig", moduleInfo("java.base"));
    }

    String previous = System.getProperty("turbine.ctSymPath");
    System.setProperty("turbine.ctSymPath", ctSym.toString());
    try {
      try (ClassPath cp8 = CtSymClassBinder.bind(8);
          ClassPath cp9 = CtSymClassBinder.bind(9);
          ClassPath cp10 = CtSymClassBinder.bind(10)) {
        assertThat(cp8).isInstanceOf(LazyZipClassPath.class);
        BytecodeBoundClass obj8 = cp8.env().get(new ClassSymbol("java/lang/Object"));
        assertThat(obj8).isNotNull();
        assertThat(obj8.jarFile()).isEqualTo(ctSym + "!789A/java.base/java/lang/Object.sig");
        assertThat(obj8.superclass()).isEqualTo(new ClassSymbol("java/lang/Object"));
        assertThat(cp8.env().get(new ClassSymbol("java/util/List"))).isNotNull();
        assertThat(cp8.env().get(new ClassSymbol("javax/xml/Parser"))).isNull();
        assertThat(cp8.env().get(new ClassSymbol("p8A/Hidden"))).isNull();
        assertThat(cp8.index().lookupPackage("p8A")).isNull();
        assertThat(cp8.moduleEnv().get(new ModuleSymbol("java.base"))).isNull();
        assertThat(cp8.resource("9A/java.base/other.txt")).isNull();

        assertThat(cp9).isInstanceOf(LazyZipClassPath.class);
        assertThat(cp9.env().get(new ClassSymbol("p8A/Hidden"))).isNotNull();

        assertThat(cp10).isInstanceOf(LazyZipClassPath.class);
        assertThat(cp10.env().get(new ClassSymbol("toplevel"))).isNull();
        assertThat(cp10.env().get(new ClassSymbol("Foo"))).isNull();
        assertThat(cp10.env().get(new ClassSymbol("9A/Foo"))).isNull();
        assertThat(cp10.index().lookupPackage("9A")).isNull();
        assertThat(cp10.env().get(new ClassSymbol("p8A/Hidden"))).isNull();
        assertThat(cp10.index().lookupPackage("p8A")).isNull();
        BytecodeBoundClass parser = cp10.env().get(new ClassSymbol("javax/xml/Parser"));
        assertThat(parser).isNotNull();
        assertThat(parser.jarFile()).isEqualTo(ctSym + "!9A/java.xml/javax/xml/Parser.sig");
        assertThat(parser.superclass()).isEqualTo(new ClassSymbol("java/lang/Object"));
        ModuleInfo mod = cp10.moduleEnv().get(new ModuleSymbol("java.base"));
        assertThat(mod).isNotNull();
        assertThat(mod.name()).isEqualTo("java.base");
        PackageScope javaLang = cp10.index().lookupPackage("java/lang");
        assertThat(javaLang).isNotNull();
        assertThat(javaLang.classes()).containsExactly(new ClassSymbol("java/lang/Object"));
        assertThat(
                cp10.index()
                    .scope()
                    .lookup(
                        new LookupKey(
                            ImmutableList.of(
                                new Ident(0, "javax"),
                                new Ident(0, "xml"),
                                new Ident(0, "Parser")))))
            .isNotNull();
      }

      assertThat(CtSymClassBinder.bind(12)).isNull();
      assertThat(CtSymClassBinder.bind(21)).isNull();
    } finally {
      if (previous == null) {
        System.clearProperty("turbine.ctSymPath");
      } else {
        System.setProperty("turbine.ctSymPath", previous);
      }
    }
  }

  private static void writeEntry(ZipOutputStream out, String name, byte[] data) throws IOException {
    out.putNextEntry(new ZipEntry(name));
    out.write(data);
  }

  private static byte[] classFile(String name) {
    ClassWriter cw = new ClassWriter(0);
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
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
}
