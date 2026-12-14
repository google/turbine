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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.lang.classfile.ClassFile.JAVA_16_VERSION;
import static java.lang.classfile.ClassFile.JAVA_9_VERSION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.google.turbine.model.Const;
import com.google.turbine.model.TurbineFlag;
import com.google.turbine.testing.AsmUtils;
import com.sun.source.util.JavacTask;
import com.sun.tools.javac.api.JavacTool;
import com.sun.tools.javac.file.JavacFileManager;
import com.sun.tools.javac.util.Context;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.UTFDataFormatException;
import java.lang.classfile.Annotation;
import java.lang.classfile.Signature;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.ModuleAttribute;
import java.lang.classfile.attribute.NestHostAttribute;
import java.lang.classfile.attribute.NestMembersAttribute;
import java.lang.classfile.attribute.RecordAttribute;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleTypeAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.ModuleDesc;
import java.lang.constant.PackageDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class ClassWriterTest {

  // a simple end-to-end test for ClassReader and ClassWriter
  @Test
  public void roundTrip() throws Exception {
    FileSystem fs = Jimfs.newFileSystem(Configuration.unix());
    Path path = fs.getPath("test/Test.java");
    Files.createDirectories(path.getParent());
    Files.write(
        path,
        ImmutableList.of(
            "package test;",
            "import java.util.List;",
            "class Test<T extends String> implements Runnable {", //
            "  public void run() {}",
            "  public <T extends Exception> void f() throws T {}",
            "  public static int X;",
            "  class Inner {}",
            "}"),
        UTF_8);
    Path out = fs.getPath("out");
    Files.createDirectories(out);

    JavacFileManager fileManager = new JavacFileManager(new Context(), false, UTF_8);
    fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, ImmutableList.of(out));
    DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
    JavacTask task =
        JavacTool.create()
            .getTask(
                new PrintWriter(
                    new BufferedWriter(new OutputStreamWriter(System.err, UTF_8)), true),
                fileManager,
                collector,
                ImmutableList.of("-source", "8", "-target", "8"),
                /* classes= */ null,
                fileManager.getJavaFileObjects(path));

    assertWithMessage(collector.getDiagnostics().toString()).that(task.call()).isTrue();

    byte[] original = Files.readAllBytes(out.resolve("test/Test.class"));
    byte[] actual = ClassWriter.writeClass(ClassReader.read(() -> "test/Test.class", original));

    assertThat(AsmUtils.textify(original, /* skipDebug= */ true))
        .isEqualTo(AsmUtils.textify(actual, /* skipDebug= */ true));
  }

  // Test that >Short.MAX_VALUE constants round-trip through the constant pool.
  // Regression test for signed-ness issues.
  @Test
  public void manyManyConstants() {
    ConstantPool pool = new ConstantPool();
    Map<Integer, String> entries = new LinkedHashMap<>();
    int i = 0;
    while (pool.nextEntry < 0xffff) {
      String value = "c" + i++;
      entries.put(pool.classInfo(value), value);
    }
    ByteArrayDataOutput bytes = ByteStreams.newDataOutput();
    ClassWriter.writeConstantPool(pool, bytes);
    ConstantPoolReader reader =
        ConstantPoolReader.readConstantPool(new ByteReader(bytes.toByteArray(), 0));
    for (Map.Entry<Integer, String> entry : entries.entrySet()) {
      assertThat(reader.classInfo(entry.getKey())).isEqualTo(entry.getValue());
    }
  }

  private static final ImmutableList<String> STRINGS =
      ImmutableList.of(
          "",
          "a",
          "java/lang/Object",
          "\0",
          "a\0b",
          "\u007f",
          "\u0080",
          "caf\u00e9",
          "\u07ff",
          "\u0800",
          "\u20ac100",
          "\uffff",
          "\ud83d\ude00",
          "\ud800",
          "\udc00x",
          "x".repeat(0xffff),
          "y".repeat(0xfffd) + "\0",
          "\u00e9".repeat(0x7fff),
          "\u0800".repeat(0x5555));

  // Test that the constant pool uses the same encodings and indices as DataOutput, and as a
  // straightforward map-based implementation.
  @Test
  public void constantPoolEntries() {
    ConstantPool pool = new ConstantPool();
    ReferenceConstantPool expected = new ReferenceConstantPool();
    for (int i = 0; i < 2; i++) {
      for (String value : STRINGS) {
        assertThat(pool.utf8(value)).isEqualTo(expected.utf8(value));
        assertThat(pool.classInfo(value)).isEqualTo(expected.classInfo(value));
        assertThat(pool.string(value)).isEqualTo(expected.string(value));
        assertThat(pool.moduleInfo(value)).isEqualTo(expected.moduleInfo(value));
        assertThat(pool.packageInfo(value)).isEqualTo(expected.packageInfo(value));
      }
      for (int value :
          new int[] {0, 1, -1, 0xff, 0xffff, 0x10000, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
        assertThat(pool.integer(value)).isEqualTo(expected.integer(value));
        assertThat(pool.floatInfo(value)).isEqualTo(expected.floatInfo(value));
        assertThat(pool.longInfo(value)).isEqualTo(expected.longInfo(value));
        assertThat(pool.doubleInfo(value)).isEqualTo(expected.doubleInfo(value));
      }
      for (float value :
          new float[] {
            0.0f,
            -0.0f,
            Float.NaN,
            Float.intBitsToFloat(0x7fc00001),
            Float.POSITIVE_INFINITY,
            Float.MIN_VALUE,
            1.5f
          }) {
        assertThat(pool.floatInfo(value)).isEqualTo(expected.floatInfo(value));
      }
      for (long value : new long[] {Long.MIN_VALUE, Long.MAX_VALUE, 1L << 32, 0xffffffffL}) {
        assertThat(pool.longInfo(value)).isEqualTo(expected.longInfo(value));
      }
      for (double value :
          new double[] {
            0.0,
            -0.0,
            Double.NaN,
            Double.longBitsToDouble(0x7ff8000000000001L),
            Double.NEGATIVE_INFINITY,
            Double.MIN_VALUE,
            1.5
          }) {
        assertThat(pool.doubleInfo(value)).isEqualTo(expected.doubleInfo(value));
      }
    }
    // Enough entries to grow the hash tables several times.
    for (int i = 0; i < 2000; i++) {
      assertThat(pool.utf8("U" + i)).isEqualTo(expected.utf8("U" + i));
      assertThat(pool.classInfo("C" + i)).isEqualTo(expected.classInfo("C" + i));
      assertThat(pool.integer(i * 31)).isEqualTo(expected.integer(i * 31));
      assertThat(pool.longInfo(i)).isEqualTo(expected.longInfo(i));
      assertThat(pool.utf8("C" + (i / 2))).isEqualTo(expected.utf8("C" + (i / 2)));
    }

    ByteArrayDataOutput actual = ByteStreams.newDataOutput();
    ClassWriter.writeConstantPool(pool, actual);
    assertThat(actual.toByteArray()).isEqualTo(expected.toByteArray());
  }

  /// A map-based constant pool that encodes its entries using [ByteArrayDataOutput].
  private static class ReferenceConstantPool {
    private final Map<ImmutableList<Object>, Integer> indices = new HashMap<>();
    private final ByteArrayDataOutput entries = ByteStreams.newDataOutput();
    private int nextEntry = 1;

    private int insert(int tag, Object value, int width, Consumer<ByteArrayDataOutput> writer) {
      ImmutableList<Object> key = ImmutableList.of(tag, value);
      Integer index = indices.get(key);
      if (index != null) {
        return index;
      }
      index = nextEntry;
      nextEntry += width;
      entries.writeByte(tag);
      writer.accept(entries);
      indices.put(key, index);
      return index;
    }

    int utf8(String value) {
      return insert(1, value, 1, out -> out.writeUTF(value));
    }

    private int reference(int tag, String value) {
      int utf8 = utf8(value);
      return insert(tag, utf8, 1, out -> out.writeShort(utf8));
    }

    int classInfo(String value) {
      return reference(7, value);
    }

    int string(String value) {
      return reference(8, value);
    }

    int moduleInfo(String value) {
      return reference(19, value);
    }

    int packageInfo(String value) {
      return reference(20, value);
    }

    int integer(int value) {
      return insert(3, value, 1, out -> out.writeInt(value));
    }

    int floatInfo(float value) {
      return insert(4, value, 1, out -> out.writeFloat(value));
    }

    int longInfo(long value) {
      return insert(5, value, 2, out -> out.writeLong(value));
    }

    int doubleInfo(double value) {
      return insert(6, value, 2, out -> out.writeDouble(value));
    }

    byte[] toByteArray() {
      ByteArrayDataOutput output = ByteStreams.newDataOutput();
      output.writeShort(nextEntry);
      output.write(entries.toByteArray());
      return output.toByteArray();
    }
  }

  // Test that UTF-8 constants that are too long fail immediately with the same exception as
  // ByteArrayDataOutput#writeUTF.
  @Test
  public void utf8TooLong() {
    String tooLong = "x".repeat(0xfffe) + "\u00e9";
    ConstantPool pool = new ConstantPool();
    AssertionError e = assertThrows(AssertionError.class, () -> pool.utf8(tooLong));
    AssertionError expected =
        assertThrows(AssertionError.class, () -> ByteStreams.newDataOutput().writeUTF(tooLong));
    assertThat(e).hasCauseThat().isInstanceOf(UTFDataFormatException.class);
    assertThat(e).hasMessageThat().isEqualTo(expected.getMessage());
    assertThat(e).hasCauseThat().hasMessageThat().isEqualTo(expected.getCause().getMessage());
  }

  @Test
  public void constantValueTooLong() {
    String value = "\u0800".repeat(0x5556);
    ClassFile classFile = classWithStringConstant(value);
    AssertionError e = assertThrows(AssertionError.class, () -> ClassWriter.writeClass(classFile));
    assertThat(e).hasCauseThat().isInstanceOf(UTFDataFormatException.class);
    assertThat(e).hasCauseThat().hasMessageThat().contains("too long: 65538 bytes");
  }

  @Test
  public void constantPoolOverflowBoundary() {
    ConstantPool pool = new ConstantPool();
    int i = 0;
    while (pool.nextEntry < 0xfffd) {
      var _ = pool.integer(i++);
    }
    assertThat(pool.nextEntry).isEqualTo(0xfffd);
    assertThat(pool.longInfo(1L)).isEqualTo(0xfffd);
    assertThat(pool.nextEntry).isEqualTo(0xffff);
    int next = i;
    AssertionError singleErr = assertThrows(AssertionError.class, () -> pool.integer(next));
    assertThat(singleErr).hasMessageThat().isEqualTo("constant pool has more than 2^16 entries");

    ConstantPool overflowPool = new ConstantPool();
    i = 0;
    while (overflowPool.nextEntry < 0xfffe) {
      var _ = overflowPool.integer(i++);
    }
    assertThat(overflowPool.nextEntry).isEqualTo(0xfffe);
    AssertionError longErr = assertThrows(AssertionError.class, () -> overflowPool.longInfo(1L));
    assertThat(longErr).hasMessageThat().isEqualTo("constant pool has more than 2^16 entries");
    assertThat(overflowPool.nextEntry).isEqualTo(0xfffe);
    AssertionError doubleErr =
        assertThrows(AssertionError.class, () -> overflowPool.doubleInfo(1.0));
    assertThat(doubleErr).hasMessageThat().isEqualTo("constant pool has more than 2^16 entries");
  }

  private static ClassFile classWithStringConstant(String value) {
    return new ClassFile(
        /* access= */ TurbineFlag.ACC_SUPER,
        /* majorVersion= */ 52,
        /* minorVersion= */ 0,
        /* name= */ "C",
        /* signature= */ null,
        /* superClass= */ "java/lang/Object",
        /* interfaces= */ ImmutableList.of(),
        /* permits= */ ImmutableList.of(),
        /* methods= */ ImmutableList.of(),
        /* fields= */ ImmutableList.of(
            new ClassFile.FieldInfo(
                TurbineFlag.ACC_STATIC | TurbineFlag.ACC_FINAL,
                "F",
                "Ljava/lang/String;",
                /* signature= */ null,
                new Const.StringValue(value),
                /* annotations= */ ImmutableList.of(),
                /* typeAnnotations= */ ImmutableList.of())),
        /* annotations= */ ImmutableList.of(),
        /* innerClasses= */ ImmutableList.of(),
        /* typeAnnotations= */ ImmutableList.of(),
        /* module= */ null,
        /* nestHost= */ null,
        /* nestMembers= */ ImmutableList.of(),
        /* record= */ null,
        /* transitiveJar= */ null);
  }

  @Test
  public void module() throws Exception {
    byte[] inputBytes =
        java.lang.classfile.ClassFile.of()
            .build(
                ClassDesc.of("module-info"),
                clb -> {
                  clb.withVersion(JAVA_9_VERSION, 0);
                  clb.withFlags(AccessFlag.MODULE);
                  clb.with(
                      ModuleAttribute.of(
                          ModuleDesc.of("mod"),
                          mb -> {
                            var _ =
                                mb.moduleFlags(AccessFlag.OPEN)
                                    .moduleVersion("mod-ver")
                                    .requires(
                                        ModuleDesc.of("r1"),
                                        ImmutableSet.of(AccessFlag.TRANSITIVE),
                                        "r1-ver")
                                    .requires(
                                        ModuleDesc.of("r2"),
                                        ImmutableSet.of(AccessFlag.STATIC_PHASE),
                                        "r2-ver")
                                    .requires(
                                        ModuleDesc.of("r3"),
                                        ImmutableSet.of(
                                            AccessFlag.STATIC_PHASE, AccessFlag.TRANSITIVE),
                                        "r3-ver")
                                    .exports(
                                        PackageDesc.of("e1"),
                                        ImmutableSet.of(AccessFlag.SYNTHETIC),
                                        ModuleDesc.of("e1m1"),
                                        ModuleDesc.of("e1m2"),
                                        ModuleDesc.of("e1m3"))
                                    .exports(
                                        PackageDesc.of("e2"),
                                        ImmutableSet.of(AccessFlag.MANDATED),
                                        ModuleDesc.of("e2m1"),
                                        ModuleDesc.of("e2m2"))
                                    .exports(
                                        PackageDesc.of("e3"),
                                        ImmutableSet.of(),
                                        ModuleDesc.of("e3m1"))
                                    .opens(
                                        PackageDesc.of("o1"),
                                        ImmutableSet.of(AccessFlag.SYNTHETIC),
                                        ModuleDesc.of("o1m1"),
                                        ModuleDesc.of("o1m2"),
                                        ModuleDesc.of("o1m3"))
                                    .opens(
                                        PackageDesc.of("o2"),
                                        ImmutableSet.of(AccessFlag.MANDATED),
                                        ModuleDesc.of("o2m1"),
                                        ModuleDesc.of("o2m2"))
                                    .opens(
                                        PackageDesc.of("o3"),
                                        ImmutableSet.of(),
                                        ModuleDesc.of("o3m1"))
                                    .uses(ClassDesc.of("u1"))
                                    .uses(ClassDesc.of("u2"))
                                    .uses(ClassDesc.of("u3"))
                                    .uses(ClassDesc.of("u4"))
                                    .provides(
                                        ClassDesc.of("p1"),
                                        ClassDesc.of("p1i1"),
                                        ClassDesc.of("p1i2"))
                                    .provides(
                                        ClassDesc.of("p2"),
                                        ClassDesc.of("p2i1"),
                                        ClassDesc.of("p2i2"),
                                        ClassDesc.of("p2i3"));
                          }));
                });
    byte[] outputBytes = ClassWriter.writeClass(ClassReader.read(() -> "module-info", inputBytes));

    assertThat(AsmUtils.textify(inputBytes, /* skipDebug= */ true))
        .isEqualTo(AsmUtils.textify(outputBytes, /* skipDebug= */ true));

    // test a round trip
    outputBytes = ClassWriter.writeClass(ClassReader.read(() -> "module-info", outputBytes));
    assertThat(AsmUtils.textify(inputBytes, /* skipDebug= */ true))
        .isEqualTo(AsmUtils.textify(outputBytes, /* skipDebug= */ true));
  }

  @Test
  public void record() {
    byte[] expectedBytes =
        java.lang.classfile.ClassFile.of()
            .build(
                ClassDesc.of("R"),
                clb -> {
                  clb.withVersion(JAVA_16_VERSION, 0);
                  clb.withFlags(AccessFlag.FINAL, AccessFlag.SUPER);
                  clb.withSuperclass(ClassDesc.of("java.lang.Record"));
                  clb.with(
                      RecordAttribute.of(
                          RecordComponentInfo.of(
                              "x",
                              ClassDesc.of("java.util.List"),
                              SignatureAttribute.of(
                                  Signature.ClassTypeSig.of(
                                      ClassDesc.of("java.util.List"),
                                      Signature.TypeArg.of(
                                          Signature.ClassTypeSig.of(ConstantDescs.CD_Integer)))),
                              RuntimeVisibleAnnotationsAttribute.of(
                                  Annotation.of(ClassDesc.of("A"))),
                              RuntimeVisibleTypeAnnotationsAttribute.of(
                                  TypeAnnotation.of(
                                      TypeAnnotation.TargetInfo.ofField(),
                                      ImmutableList.of(),
                                      Annotation.of(ClassDesc.of("A"))))),
                          RecordComponentInfo.of("y", ConstantDescs.CD_int, ImmutableList.of())));
                });

    ClassFile classFile =
        new ClassFile(
            /* access= */ TurbineFlag.ACC_FINAL | TurbineFlag.ACC_SUPER,
            /* majorVersion= */ 60,
            /* minorVersion= */ 0,
            /* name= */ "R",
            /* signature= */ null,
            /* superClass= */ "java/lang/Record",
            /* interfaces= */ ImmutableList.of(),
            /* permits= */ ImmutableList.of(),
            /* methods= */ ImmutableList.of(),
            /* fields= */ ImmutableList.of(),
            /* annotations= */ ImmutableList.of(),
            /* innerClasses= */ ImmutableList.of(),
            /* typeAnnotations= */ ImmutableList.of(),
            /* module= */ null,
            /* nestHost= */ null,
            /* nestMembers= */ ImmutableList.of(),
            /* record= */ new ClassFile.RecordInfo(
                ImmutableList.of(
                    new ClassFile.RecordInfo.RecordComponentInfo(
                        "x",
                        "Ljava/util/List;",
                        "Ljava/util/List<Ljava/lang/Integer;>;",
                        ImmutableList.of(
                            new ClassFile.AnnotationInfo(
                                "LA;",
                                ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE,
                                ImmutableMap.of())),
                        ImmutableList.of(
                            new ClassFile.TypeAnnotationInfo(
                                ClassFile.TypeAnnotationInfo.TargetType.FIELD,
                                ClassFile.TypeAnnotationInfo.EMPTY_TARGET,
                                ClassFile.TypeAnnotationInfo.TypePath.root(),
                                new ClassFile.AnnotationInfo(
                                    "LA;",
                                    ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE,
                                    ImmutableMap.of())))),
                    new ClassFile.RecordInfo.RecordComponentInfo(
                        "y", "I", null, ImmutableList.of(), ImmutableList.of()))),
            /* transitiveJar= */ null);

    byte[] actualBytes = ClassWriter.writeClass(classFile);

    assertThat(AsmUtils.textify(actualBytes, /* skipDebug= */ true))
        .isEqualTo(AsmUtils.textify(expectedBytes, /* skipDebug= */ true));
  }

  @Test
  public void nestHost() {
    byte[] expectedBytes =
        java.lang.classfile.ClassFile.of()
            .build(
                ClassDesc.of("N"),
                clb -> {
                  clb.withVersion(JAVA_16_VERSION, 0);
                  clb.withFlags(AccessFlag.SUPER);
                  clb.with(NestHostAttribute.of(ClassDesc.of("H")));
                  clb.with(
                      NestMembersAttribute.ofSymbols(
                          ClassDesc.of("A"), ClassDesc.of("B"), ClassDesc.of("C")));
                });

    ClassFile classFile =
        new ClassFile(
            /* access= */ TurbineFlag.ACC_SUPER,
            /* majorVersion= */ 60,
            /* minorVersion= */ 0,
            /* name= */ "N",
            /* signature= */ null,
            /* superClass= */ null,
            /* interfaces= */ ImmutableList.of(),
            /* permits= */ ImmutableList.of(),
            /* methods= */ ImmutableList.of(),
            /* fields= */ ImmutableList.of(),
            /* annotations= */ ImmutableList.of(),
            /* innerClasses= */ ImmutableList.of(),
            /* typeAnnotations= */ ImmutableList.of(),
            /* module= */ null,
            /* nestHost= */ "H",
            /* nestMembers= */ ImmutableList.of("A", "B", "C"),
            /* record= */ null,
            /* transitiveJar= */ null);

    byte[] actualBytes = ClassWriter.writeClass(classFile);

    assertThat(AsmUtils.textify(actualBytes, /* skipDebug= */ true))
        .isEqualTo(AsmUtils.textify(expectedBytes, /* skipDebug= */ true));
  }
}
