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

package com.google.turbine.binder.bytecode;

import static com.google.common.collect.Iterables.getOnlyElement;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static com.google.turbine.testing.TestClassPaths.TURBINE_BOOTCLASSPATH;
import static java.lang.classfile.ClassFile.ACC_BRIDGE;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.classfile.ClassFile.ACC_SYNTHETIC;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.util.Objects.requireNonNull;
import static org.junit.Assert.assertThrows;

import com.google.common.base.VerifyException;
import com.google.turbine.binder.bound.TurbineClassValue;
import com.google.turbine.binder.bound.TypeBoundClass;
import com.google.turbine.binder.bound.TypeBoundClass.FieldInfo;
import com.google.turbine.binder.bound.TypeBoundClass.MethodInfo;
import com.google.turbine.binder.bound.TypeBoundClass.ParamInfo;
import com.google.turbine.binder.env.CompoundEnv;
import com.google.turbine.binder.env.Env;
import com.google.turbine.binder.sym.ClassSymbol;
import com.google.turbine.model.TurbineFlag;
import com.google.turbine.model.TurbineTyKind;
import com.google.turbine.type.Type;
import com.google.turbine.type.Type.ClassTy;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.attribute.MethodParametersAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class BytecodeBoundClassTest {

  static class NoInterfaces {}

  abstract static class RawInterfaces implements Serializable {}

  abstract static class GenericInterfaces implements List<String> {}

  @Test
  public void interfaceTypes() {
    TypeBoundClass noInterfaces = getBytecodeBoundClass(NoInterfaces.class);
    TypeBoundClass rawInterfaces = getBytecodeBoundClass(RawInterfaces.class);
    TypeBoundClass genericInterfaces = getBytecodeBoundClass(GenericInterfaces.class);

    assertThat(noInterfaces.interfaceTypes()).isEmpty();

    assertThat(rawInterfaces.interfaceTypes()).hasSize(1);
    assertThat(((ClassTy) rawInterfaces.interfaceTypes().getFirst()).sym())
        .isEqualTo(new ClassSymbol("java/io/Serializable"));
    assertThat(((ClassTy) rawInterfaces.interfaceTypes().getFirst()).classes().getLast().targs())
        .isEmpty();

    assertThat(genericInterfaces.interfaceTypes()).hasSize(1);
    assertThat(((ClassTy) genericInterfaces.interfaceTypes().getFirst()).sym())
        .isEqualTo(new ClassSymbol("java/util/List"));
    assertThat(
            ((ClassTy) genericInterfaces.interfaceTypes().getFirst()).classes().getLast().targs())
        .hasSize(1);
    assertThat(
            ((ClassTy)
                    ((ClassTy) genericInterfaces.interfaceTypes().getFirst())
                        .classes()
                        .getLast()
                        .targs()
                        .getFirst())
                .sym())
        .isEqualTo(new ClassSymbol("java/lang/String"));
  }

  @SuppressWarnings({"deprecation", "TypeNameShadowing", "InlineMeSuggester"})
  static class HasMethod {
    @Deprecated
    <X, Y extends X, Z extends Throwable> @Nullable X foo(@Deprecated X bar, Y baz)
        throws IOException, Z {
      return null;
    }

    void baz() throws IOException {
      throw new IOException();
    }
  }

  @Test
  public void methodTypes() {
    MethodInfo m =
        getBytecodeBoundClass(HasMethod.class).methods().stream()
            .filter(x -> x.name().equals("foo"))
            .collect(onlyElement());

    assertThat(m.tyParams()).hasSize(3);
    assertThat(m.parameters().getFirst().annotations()).hasSize(1);
    assertThat(m.parameters().getFirst().name()).isEqualTo("bar");
    assertThat(m.exceptions()).hasSize(2);

    MethodInfo b =
        getBytecodeBoundClass(HasMethod.class).methods().stream()
            .filter(x -> x.name().equals("baz"))
            .collect(onlyElement());
    assertThat(b.exceptions()).hasSize(1);
  }

  @Test
  public void missingMethodParameters() {
    String name = HasMethod.class.getName().replace('.', '/');
    String path = "/" + name + ".class";
    byte[] bytes = toByteArrayOrDie(requireNonNull(getClass().getResourceAsStream(path), path));
    byte[] stripped =
        ClassFile.of()
            .transformClass(
                ClassFile.of().parse(bytes),
                ClassTransform.transformingMethods(
                    MethodTransform.dropping(e -> e instanceof MethodParametersAttribute)));

    BytecodeBoundClass c =
        new BytecodeBoundClass(
            new ClassSymbol(name), () -> stripped, TURBINE_BOOTCLASSPATH.env(), () -> "test.jar");
    MethodInfo m = c.methods().stream().filter(x -> x.name().equals("foo")).collect(onlyElement());

    assertThat(m.parameters()).hasSize(2);
    ParamInfo first = m.parameters().get(0);
    ParamInfo second = m.parameters().get(1);
    assertThat(first.name()).isNull();
    assertThat(first.sym().index()).isEqualTo(0);
    assertThat(first.annotations()).hasSize(1);
    assertThat(second.name()).isNull();
    assertThat(second.sym().index()).isEqualTo(1);
    assertThat(second.annotations()).isEmpty();
    assertThat(first.sym()).isNotEqualTo(second.sym());
  }

  @interface VoidAnno {
    Class<?> a() default void.class;

    Class<?> b() default int[].class;
  }

  @Test
  public void voidAnno() {
    BytecodeBoundClass c = getBytecodeBoundClass(VoidAnno.class);

    assertThat(c.methods()).hasSize(2);
    assertThat(((TurbineClassValue) c.methods().getFirst().defaultValue()).type().tyKind())
        .isEqualTo(Type.TyKind.VOID_TY);
    assertThat(((TurbineClassValue) c.methods().get(1).defaultValue()).type().tyKind())
        .isEqualTo(Type.TyKind.ARRAY_TY);
  }

  static class HasField {
    @Deprecated List<String> foo;
  }

  @Test
  public void fieldTypes() {
    FieldInfo f =
        getBytecodeBoundClass(HasField.class).fields().stream()
            .filter(x -> x.name().equals("foo"))
            .collect(onlyElement());

    assertThat(((ClassTy) f.type()).classes().getLast().targs()).hasSize(1);
    assertThat(f.annotations()).hasSize(1);
  }

  interface Y {
    Object f();
  }

  interface X extends Y {
    String f();
  }

  @Test
  public void covariantBridges() {
    assertThat(getBytecodeBoundClass(X.class, Y.class).methods()).hasSize(1);
  }

  interface A<T> {
    void f(T t);
  }

  interface B<T extends Number> extends A<T> {
    @Override
    void f(T t);
  }

  interface C<T extends Integer> extends B<T> {
    @Override
    void f(T t);
  }

  @Test
  public void genericBridges() {
    assertThat(getBytecodeBoundClass(C.class, B.class, A.class).methods()).hasSize(1);
  }

  interface D {
    default void f() {}
  }

  @Test
  public void defaultMethods() {
    assertThat(
            (getOnlyElement(getBytecodeBoundClass(D.class).methods()).access()
                & TurbineFlag.ACC_DEFAULT))
        .isEqualTo(TurbineFlag.ACC_DEFAULT);
  }

  record R(int x, int y) {}

  @Test
  public void recordKind() {
    assertThat(getBytecodeBoundClass(R.class).kind()).isEqualTo(TurbineTyKind.RECORD);
  }

  @Test
  public void syntheticMethods() {
    byte[] bytes =
        ClassFile.of()
            .build(
                ClassDesc.of("test.Synthetic"),
                cb ->
                    cb.withMethod("declared", MethodTypeDesc.of(CD_void), ACC_PUBLIC, _ -> {})
                        .withMethod(
                            "getValue$annotations",
                            MethodTypeDesc.of(CD_void),
                            ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC,
                            mb ->
                                mb.with(
                                    RuntimeVisibleAnnotationsAttribute.of(
                                        Annotation.of(ClassDesc.of("java.lang.Deprecated")))))
                        .withMethod(
                            "other$synthetic",
                            MethodTypeDesc.of(CD_void),
                            ACC_PUBLIC | ACC_STATIC | ACC_SYNTHETIC,
                            _ -> {})
                        .withMethod(
                            "bridge",
                            MethodTypeDesc.of(CD_Object),
                            ACC_PUBLIC | ACC_SYNTHETIC | ACC_BRIDGE,
                            _ -> {}));
    BytecodeBoundClass c =
        new BytecodeBoundClass(
            new ClassSymbol("test/Synthetic"),
            () -> bytes,
            TURBINE_BOOTCLASSPATH.env(),
            () -> "test.jar");

    assertThat(c.methods().stream().map(MethodInfo::name)).containsExactly("declared");

    // Non-synthetic methods and bridges are skipped even if the filter accepts them.
    assertThat(c.syntheticMethods((_, _) -> true).stream().map(MethodInfo::name))
        .containsExactly("getValue$annotations", "other$synthetic")
        .inOrder();
    MethodInfo annotations =
        getOnlyElement(
            c.syntheticMethods(
                (name, descriptor) -> name.endsWith("$annotations") && descriptor.equals("()V")));
    assertThat(annotations.name()).isEqualTo("getValue$annotations");
    assertThat(getOnlyElement(annotations.annotations()).sym())
        .isEqualTo(new ClassSymbol("java/lang/Deprecated"));

    assertThat(c.classFileWithSyntheticMethods().methods().stream().map(m -> m.name()))
        .containsExactly("declared", "getValue$annotations", "other$synthetic")
        .inOrder();

    BytecodeBoundClass wrongName =
        new BytecodeBoundClass(
            new ClassSymbol("test/Other"),
            () -> bytes,
            TURBINE_BOOTCLASSPATH.env(),
            () -> "test.jar");
    assertThrows(VerifyException.class, wrongName::classFileWithSyntheticMethods);
  }

  private static byte[] toByteArrayOrDie(InputStream is) {
    try {
      return is.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private BytecodeBoundClass getBytecodeBoundClass(
      Env<ClassSymbol, BytecodeBoundClass> env, Class<?> clazz) {
    String name = clazz.getName().replace('.', '/');
    String path = "/" + name + ".class";
    return new BytecodeBoundClass(
        new ClassSymbol(name),
        () -> toByteArrayOrDie(requireNonNull(getClass().getResourceAsStream(path), path)),
        env,
        () -> "test.jar");
  }

  private BytecodeBoundClass getBytecodeBoundClass(Class<?> clazz, Class<?>... classpath) {
    Map<ClassSymbol, BytecodeBoundClass> map = new HashMap<>();
    Env<ClassSymbol, BytecodeBoundClass> env =
        CompoundEnv.of(TURBINE_BOOTCLASSPATH.env())
            .append(
                new Env<ClassSymbol, BytecodeBoundClass>() {
                  @Override
                  public @Nullable BytecodeBoundClass get(ClassSymbol sym) {
                    return map.get(sym);
                  }
                });
    addClass(clazz, map, env);
    addClass(BytecodeBoundClassTest.class, map, env);
    for (Class<?> c : classpath) {
      addClass(c, map, env);
    }
    return getBytecodeBoundClass(env, clazz);
  }

  private void addClass(
      Class<?> clazz,
      Map<ClassSymbol, BytecodeBoundClass> map,
      Env<ClassSymbol, BytecodeBoundClass> env) {
    map.put(new ClassSymbol(clazz.getName().replace('.', '/')), getBytecodeBoundClass(env, clazz));
  }
}
