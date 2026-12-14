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
import java.lang.classfile.Attribute;
import java.lang.classfile.Attributes;
import java.lang.classfile.Signature;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.MethodParametersAttribute;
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
    ConstantPoolReader reader =
        ConstantPoolReader.readConstantPool(new ByteReader(serializeConstantPool(pool), 0));
    for (Map.Entry<Integer, String> entry : entries.entrySet()) {
      assertThat(reader.classInfo(entry.getKey())).isEqualTo(entry.getValue());
    }
  }

  private static byte[] serializeConstantPool(ConstantPool pool) {
    byte[] result = new byte[pool.serializedSize()];
    int end = pool.copyTo(result, 0);
    assertThat(end).isEqualTo(result.length);
    return result;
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

    assertThat(serializeConstantPool(pool)).isEqualTo(expected.toByteArray());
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

    // Pin the backpatched Module attribute constant-pool order: "Module" is added after the
    // attribute payload entries.
    var parsed = java.lang.classfile.ClassFile.of().parse(outputBytes);
    ModuleAttribute modAttr = parsed.findAttribute(Attributes.module()).orElseThrow();
    assertThat(modAttr.attributeName().index())
        .isGreaterThan(modAttr.provides().getLast().providesWith().getLast().index());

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

  @Test
  public void byteWriterBackpatchAcrossGrowth() {
    ByteWriter writer = new ByteWriter();
    int u1Pos = writer.reserve(1);
    int u2Pos = writer.reserve(2);
    int u4Pos = writer.reserve(4);
    for (int i = 0; i < 400; i++) {
      writer.writeU2(i);
    }
    writer.putU1(u1Pos, 0xab);
    writer.putU2(u2Pos, 0xcdef);
    writer.putU4(u4Pos, 0x12345678);

    byte[] out = new byte[writer.position() + 4];
    writer.copyTo(out, 2);
    ByteReader reader = new ByteReader(out, 2);
    assertThat(reader.u1()).isEqualTo(0xab);
    assertThat(reader.u2()).isEqualTo(0xcdef);
    assertThat(reader.u4()).isEqualTo(0x12345678);
    for (int i = 0; i < 400; i++) {
      assertThat(reader.u2()).isEqualTo(i);
    }

    // Exercise growth where needed > 2 * initial capacity.
    ByteWriter big = new ByteWriter();
    int start = big.reserve(10_000);
    assertThat(start).isEqualTo(0);
    assertThat(big.position()).isEqualTo(10_000);
  }

  @Test
  public void allAttributesAndBufferGrowth() {
    ClassFile classFile = richClassFile();
    byte[] written = ClassWriter.writeClass(classFile);

    var parsed = java.lang.classfile.ClassFile.of().parse(written);
    assertThat(parsed.thisClass().asInternalName()).isEqualTo("p/Rich");
    assertThat(attributeNames(parsed.attributes()))
        .containsExactly(
            "InnerClasses",
            "Deprecated",
            "RuntimeVisibleAnnotations",
            "RuntimeInvisibleAnnotations",
            "RuntimeVisibleTypeAnnotations",
            "RuntimeInvisibleTypeAnnotations",
            "Signature",
            "PermittedSubclasses",
            "TurbineTransitiveJar")
        .inOrder();
    assertThat(attributeNames(parsed.fields().get(0).attributes()))
        .containsExactly("ConstantValue");
    var annotatedField = parsed.fields().get(9);
    assertThat(attributeNames(annotatedField.attributes()))
        .containsExactly(
            "Signature",
            "Deprecated",
            "RuntimeVisibleAnnotations",
            "RuntimeInvisibleAnnotations",
            "RuntimeVisibleTypeAnnotations",
            "RuntimeInvisibleTypeAnnotations")
        .inOrder();
    var fieldTypeAnno =
        annotatedField
            .findAttribute(Attributes.runtimeVisibleTypeAnnotations())
            .orElseThrow()
            .annotations()
            .get(0);
    assertThat(
            fieldTypeAnno.targetPath().stream()
                .map(c -> c.typePathKind().name() + ":" + c.typeArgumentIndex())
                .toList())
        .containsExactly("ARRAY:0", "INNER_TYPE:0", "WILDCARD:0", "TYPE_ARGUMENT:2")
        .inOrder();
    assertThat(attributeNames(parsed.methods().get(0).attributes()))
        .containsExactly(
            "Deprecated",
            "RuntimeVisibleAnnotations",
            "RuntimeInvisibleAnnotations",
            "RuntimeVisibleTypeAnnotations",
            "RuntimeInvisibleTypeAnnotations",
            "Signature",
            "RuntimeVisibleParameterAnnotations",
            "RuntimeInvisibleParameterAnnotations",
            "Exceptions",
            "AnnotationDefault",
            "MethodParameters")
        .inOrder();

    ClassFile reread = ClassReader.read(() -> "p/Rich.class", written);
    assertThat(reread.transitiveJar()).isEqualTo("deps/lib.jar");
    byte[] roundTripped = ClassWriter.writeClass(reread);
    assertThat(AsmUtils.textify(roundTripped, /* skipDebug= */ true))
        .isEqualTo(AsmUtils.textify(written, /* skipDebug= */ true));
    assertThat(roundTripped).isEqualTo(written);
  }

  @Test
  public void emptyParameterAnnotationsOmitted() {
    ClassFile classFile =
        new ClassFile(
            /* access= */ TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_SUPER,
            /* majorVersion= */ 61,
            /* minorVersion= */ 0,
            /* name= */ "p/EmptyParams",
            /* signature= */ null,
            /* superClass= */ "java/lang/Object",
            /* interfaces= */ ImmutableList.of(),
            /* permits= */ ImmutableList.of(),
            /* methods= */ ImmutableList.of(
                new ClassFile.MethodInfo(
                    TurbineFlag.ACC_PUBLIC,
                    "f",
                    "(II)V",
                    /* signature= */ null,
                    /* exceptions= */ ImmutableList.of(),
                    /* defaultValue= */ null,
                    /* annotations= */ ImmutableList.of(),
                    ImmutableList.of(ImmutableList.of(), ImmutableList.of()),
                    /* typeAnnotations= */ ImmutableList.of(),
                    /* parameters= */ ImmutableList.of())),
            /* fields= */ ImmutableList.of(),
            /* annotations= */ ImmutableList.of(),
            /* innerClasses= */ ImmutableList.of(),
            /* typeAnnotations= */ ImmutableList.of(),
            /* module= */ null,
            /* nestHost= */ null,
            /* nestMembers= */ ImmutableList.of(),
            /* record= */ null,
            /* transitiveJar= */ null);

    var parsed = java.lang.classfile.ClassFile.of().parse(ClassWriter.writeClass(classFile));
    assertThat(parsed.methods().get(0).attributes()).isEmpty();
  }

  @Test
  public void deprecatedAttributePrecedesAnnotations() {
    ImmutableList<ClassFile.AnnotationInfo> annotations =
        ImmutableList.of(
            new ClassFile.AnnotationInfo(
                "Lp/Vis;", ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE, ImmutableMap.of()),
            new ClassFile.AnnotationInfo(
                "Ljava/lang/Deprecated;",
                ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE,
                ImmutableMap.of()),
            new ClassFile.AnnotationInfo(
                "Lp/Invis;",
                ClassFile.AnnotationInfo.RuntimeVisibility.INVISIBLE,
                ImmutableMap.of()));
    ClassFile classFile =
        new ClassFile(
            /* access= */ TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_SUPER,
            /* majorVersion= */ 61,
            /* minorVersion= */ 0,
            /* name= */ "p/Dep",
            /* signature= */ null,
            /* superClass= */ "java/lang/Object",
            /* interfaces= */ ImmutableList.of(),
            /* permits= */ ImmutableList.of(),
            /* methods= */ ImmutableList.of(
                new ClassFile.MethodInfo(
                    TurbineFlag.ACC_PUBLIC,
                    "m",
                    "()V",
                    /* signature= */ null,
                    /* exceptions= */ ImmutableList.of(),
                    /* defaultValue= */ null,
                    annotations,
                    /* parameterAnnotations= */ ImmutableList.of(),
                    /* typeAnnotations= */ ImmutableList.of(),
                    /* parameters= */ ImmutableList.of())),
            /* fields= */ ImmutableList.of(
                new ClassFile.FieldInfo(
                    TurbineFlag.ACC_PUBLIC,
                    "f",
                    "I",
                    /* signature= */ null,
                    /* value= */ null,
                    annotations,
                    /* typeAnnotations= */ ImmutableList.of())),
            annotations,
            /* innerClasses= */ ImmutableList.of(),
            /* typeAnnotations= */ ImmutableList.of(),
            /* module= */ null,
            /* nestHost= */ null,
            /* nestMembers= */ ImmutableList.of(),
            /* record= */ null,
            /* transitiveJar= */ null);

    var parsed = java.lang.classfile.ClassFile.of().parse(ClassWriter.writeClass(classFile));
    assertThat(attributeNames(parsed.attributes()))
        .containsExactly("Deprecated", "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations")
        .inOrder();
    assertThat(attributeNames(parsed.fields().get(0).attributes()))
        .containsExactly("Deprecated", "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations")
        .inOrder();
    assertThat(attributeNames(parsed.methods().get(0).attributes()))
        .containsExactly("Deprecated", "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations")
        .inOrder();
  }

  private static ImmutableList<String> attributeNames(Iterable<Attribute<?>> attributes) {
    ImmutableList.Builder<String> names = ImmutableList.builder();
    for (Attribute<?> attribute : attributes) {
      names.add(attribute.attributeName().stringValue());
    }
    return names.build();
  }

  @Test
  public void methodParametersWithNullName() {
    ClassFile classFile =
        new ClassFile(
            /* access= */ TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_SUPER,
            /* majorVersion= */ 61,
            /* minorVersion= */ 0,
            /* name= */ "P",
            /* signature= */ null,
            /* superClass= */ "java/lang/Object",
            /* interfaces= */ ImmutableList.of(),
            /* permits= */ ImmutableList.of(),
            /* methods= */ ImmutableList.of(
                new ClassFile.MethodInfo(
                    TurbineFlag.ACC_PUBLIC,
                    "f",
                    "(II)V",
                    /* signature= */ null,
                    /* exceptions= */ ImmutableList.of(),
                    /* defaultValue= */ null,
                    /* annotations= */ ImmutableList.of(),
                    /* parameterAnnotations= */ ImmutableList.of(),
                    /* typeAnnotations= */ ImmutableList.of(),
                    ImmutableList.of(
                        new ClassFile.MethodInfo.ParameterInfo("a", TurbineFlag.ACC_FINAL),
                        new ClassFile.MethodInfo.ParameterInfo(/* name= */ null, 0)))),
            /* fields= */ ImmutableList.of(),
            /* annotations= */ ImmutableList.of(),
            /* innerClasses= */ ImmutableList.of(),
            /* typeAnnotations= */ ImmutableList.of(),
            /* module= */ null,
            /* nestHost= */ null,
            /* nestMembers= */ ImmutableList.of(),
            /* record= */ null,
            /* transitiveJar= */ null);

    byte[] written = ClassWriter.writeClass(classFile);
    var parsed = java.lang.classfile.ClassFile.of().parse(written);
    MethodParametersAttribute attr =
        parsed.methods().get(0).findAttribute(Attributes.methodParameters()).orElseThrow();
    assertThat(attr.parameters()).hasSize(2);
    assertThat(attr.parameters().get(0).name().orElseThrow().stringValue()).isEqualTo("a");
    assertThat(attr.parameters().get(1).name()).isEmpty();
  }

  private static ClassFile richClassFile() {
    ClassFile.AnnotationInfo nestedAnno =
        new ClassFile.AnnotationInfo(
            "Lp/Nested;",
            ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE,
            ImmutableMap.of(
                "b",
                    new ClassFile.AnnotationInfo.ElementValue.ConstValue(
                        new Const.ByteValue((byte) 1)),
                "c", new ClassFile.AnnotationInfo.ElementValue.ConstValue(new Const.CharValue('A')),
                "s",
                    new ClassFile.AnnotationInfo.ElementValue.ConstValue(
                        new Const.ShortValue((short) 2)),
                "i", new ClassFile.AnnotationInfo.ElementValue.ConstValue(new Const.IntValue(3)),
                "j", new ClassFile.AnnotationInfo.ElementValue.ConstValue(new Const.LongValue(4L)),
                "f",
                    new ClassFile.AnnotationInfo.ElementValue.ConstValue(
                        new Const.FloatValue(5.5f)),
                "d",
                    new ClassFile.AnnotationInfo.ElementValue.ConstValue(
                        new Const.DoubleValue(6.5)),
                "z",
                    new ClassFile.AnnotationInfo.ElementValue.ConstValue(
                        new Const.BooleanValue(true)),
                "str",
                    new ClassFile.AnnotationInfo.ElementValue.ConstValue(
                        new Const.StringValue("hi"))));

    // Large array to force body buffer resizing while a backpatched attribute length is open.
    ImmutableList.Builder<ClassFile.AnnotationInfo.ElementValue> bigArray = ImmutableList.builder();
    for (int i = 0; i < 150; i++) {
      bigArray.add(
          new ClassFile.AnnotationInfo.ElementValue.ConstValue(
              new Const.StringValue("element_" + i)));
    }
    ClassFile.AnnotationInfo visibleBigAnno =
        new ClassFile.AnnotationInfo(
            "Lp/Vis;",
            ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE,
            ImmutableMap.of(
                "arr", new ClassFile.AnnotationInfo.ElementValue.ArrayValue(bigArray.build()),
                "e", new ClassFile.AnnotationInfo.ElementValue.EnumConstValue("Lp/E;", "V"),
                "cls",
                    new ClassFile.AnnotationInfo.ElementValue.ConstTurbineClassValue(
                        "Ljava/lang/String;"),
                "ann",
                    new ClassFile.AnnotationInfo.ElementValue.ConstTurbineAnnotationValue(
                        nestedAnno)));
    ClassFile.AnnotationInfo deprecatedAnno =
        new ClassFile.AnnotationInfo(
            "Ljava/lang/Deprecated;",
            ClassFile.AnnotationInfo.RuntimeVisibility.VISIBLE,
            ImmutableMap.of());
    ClassFile.AnnotationInfo invisibleAnno =
        new ClassFile.AnnotationInfo(
            "Lp/Invis;", ClassFile.AnnotationInfo.RuntimeVisibility.INVISIBLE, ImmutableMap.of());

    ClassFile.TypeAnnotationInfo.TypePath deepPath =
        ClassFile.TypeAnnotationInfo.TypePath.root().array().nested().wild().typeArgument(2);

    ImmutableList<ClassFile.FieldInfo> fields =
        ImmutableList.of(
            fieldWithConst("F_INT", "I", new Const.IntValue(42)),
            fieldWithConst("F_CHAR", "C", new Const.CharValue('Z')),
            fieldWithConst("F_SHORT", "S", new Const.ShortValue((short) -7)),
            fieldWithConst("F_BYTE", "B", new Const.ByteValue((byte) 3)),
            fieldWithConst("F_LONG", "J", new Const.LongValue(1234567890123L)),
            fieldWithConst("F_DOUBLE", "D", new Const.DoubleValue(-0.0)),
            fieldWithConst("F_FLOAT", "F", new Const.FloatValue(Float.NaN)),
            fieldWithConst("F_BOOL", "Z", new Const.BooleanValue(true)),
            fieldWithConst("F_STR", "Ljava/lang/String;", new Const.StringValue("hello")),
            new ClassFile.FieldInfo(
                TurbineFlag.ACC_PUBLIC,
                "annotated",
                "Ljava/util/List;",
                "Ljava/util/List<Ljava/lang/String;>;",
                /* value= */ null,
                ImmutableList.of(deprecatedAnno, invisibleAnno),
                ImmutableList.of(
                    new ClassFile.TypeAnnotationInfo(
                        ClassFile.TypeAnnotationInfo.TargetType.FIELD,
                        ClassFile.TypeAnnotationInfo.EMPTY_TARGET,
                        deepPath,
                        visibleBigAnno),
                    new ClassFile.TypeAnnotationInfo(
                        ClassFile.TypeAnnotationInfo.TargetType.FIELD,
                        ClassFile.TypeAnnotationInfo.EMPTY_TARGET,
                        ClassFile.TypeAnnotationInfo.TypePath.root(),
                        invisibleAnno))));

    ImmutableList<ClassFile.MethodInfo> methods =
        ImmutableList.of(
            new ClassFile.MethodInfo(
                TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_ABSTRACT,
                "m",
                "(IIII)Ljava/lang/String;",
                "<U:Ljava/lang/Object;>(IIII)Ljava/lang/String;",
                ImmutableList.of("java/io/IOException"),
                new ClassFile.AnnotationInfo.ElementValue.ConstValue(new Const.StringValue("def")),
                ImmutableList.of(deprecatedAnno, visibleBigAnno, invisibleAnno),
                ImmutableList.of(
                    ImmutableList.of(),
                    ImmutableList.of(visibleBigAnno),
                    ImmutableList.of(invisibleAnno),
                    ImmutableList.of(visibleBigAnno, invisibleAnno)),
                ImmutableList.of(
                    new ClassFile.TypeAnnotationInfo(
                        ClassFile.TypeAnnotationInfo.TargetType.METHOD_TYPE_PARAMETER,
                        ClassFile.TypeAnnotationInfo.TypeParameterTarget.create(0),
                        ClassFile.TypeAnnotationInfo.TypePath.root(),
                        visibleBigAnno),
                    new ClassFile.TypeAnnotationInfo(
                        ClassFile.TypeAnnotationInfo.TargetType.METHOD_FORMAL_PARAMETER,
                        ClassFile.TypeAnnotationInfo.FormalParameterTarget.create(1),
                        deepPath,
                        invisibleAnno),
                    new ClassFile.TypeAnnotationInfo(
                        ClassFile.TypeAnnotationInfo.TargetType.METHOD_THROWS,
                        ClassFile.TypeAnnotationInfo.ThrowsTarget.create(0),
                        ClassFile.TypeAnnotationInfo.TypePath.root(),
                        visibleBigAnno)),
                ImmutableList.of(
                    new ClassFile.MethodInfo.ParameterInfo("p0", TurbineFlag.ACC_FINAL),
                    new ClassFile.MethodInfo.ParameterInfo("p1", 0),
                    new ClassFile.MethodInfo.ParameterInfo("p2", 0),
                    new ClassFile.MethodInfo.ParameterInfo("p3", 0))));

    return new ClassFile(
        /* access= */ TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_SUPER,
        /* majorVersion= */ 61,
        /* minorVersion= */ 0,
        /* name= */ "p/Rich",
        /* signature= */ "<T:Ljava/lang/Object;>Ljava/lang/Object;Ljava/io/Serializable;",
        /* superClass= */ "java/lang/Object",
        /* interfaces= */ ImmutableList.of("java/io/Serializable"),
        /* permits= */ ImmutableList.of("p/Sub1", "p/Sub2"),
        /* methods= */ methods,
        /* fields= */ fields,
        /* annotations= */ ImmutableList.of(deprecatedAnno, visibleBigAnno, invisibleAnno),
        /* innerClasses= */ ImmutableList.of(
            new ClassFile.InnerClass("p/Rich$Inner", "p/Rich", "Inner", TurbineFlag.ACC_PUBLIC)),
        /* typeAnnotations= */ ImmutableList.of(
            new ClassFile.TypeAnnotationInfo(
                ClassFile.TypeAnnotationInfo.TargetType.SUPERTYPE,
                ClassFile.TypeAnnotationInfo.SuperTypeTarget.create(0),
                deepPath,
                visibleBigAnno),
            new ClassFile.TypeAnnotationInfo(
                ClassFile.TypeAnnotationInfo.TargetType.CLASS_TYPE_PARAMETER_BOUND,
                ClassFile.TypeAnnotationInfo.TypeParameterBoundTarget.create(0, 0),
                ClassFile.TypeAnnotationInfo.TypePath.root(),
                invisibleAnno)),
        /* module= */ null,
        /* nestHost= */ null,
        /* nestMembers= */ ImmutableList.of(),
        /* record= */ null,
        /* transitiveJar= */ "deps/lib.jar");
  }

  private static ClassFile.FieldInfo fieldWithConst(String name, String desc, Const.Value value) {
    return new ClassFile.FieldInfo(
        TurbineFlag.ACC_PUBLIC | TurbineFlag.ACC_STATIC | TurbineFlag.ACC_FINAL,
        name,
        desc,
        /* signature= */ null,
        value,
        ImmutableList.of(),
        ImmutableList.of());
  }
}
