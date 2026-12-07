/*
 * Copyright 2015 Ben Manes. All Rights Reserved.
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
package com.github.benmanes.caffeine.jcache.copy;

import static com.github.benmanes.caffeine.jcache.JCacheFixture.nullRef;
import static com.github.benmanes.caffeine.jcache.copy.AbstractCopier.javaDeepCopyStrategies;
import static com.github.benmanes.caffeine.jcache.copy.AbstractCopier.javaImmutableClasses;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Month;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.function.Function;
import java.util.stream.Stream;

import javax.cache.CacheException;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.collect.ImmutableSet;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressFBWarnings("SEC_SIDE_EFFECT_CONSTRUCTOR")
final class JavaSerializationCopierTest {

  @ParameterizedTest @MethodSource("nullArgs")
  void constructor_null(Set<Class<?>> immutableClasses,
      Map<Class<?>, Function<Object, Object>> deepCopyStrategies) {
    assertThrows(NullPointerException.class, () ->
        new JavaSerializationCopier(immutableClasses, deepCopyStrategies));
  }

  @ParameterizedTest @MethodSource("copiers")
  void null_object(Copier copier) {
    assertThrows(NullPointerException.class, () -> copy(copier, nullRef()));
  }

  @ParameterizedTest @MethodSource("copiers")
  void null_classLoader(Copier copier) {
    assertThrows(NullPointerException.class, () -> copier.copy(1, nullRef()));
  }

  @ParameterizedTest @MethodSource("copiers")
  void serializable_fail(JavaSerializationCopier copier) {
    assertThrows(CacheException.class, () -> copier.serialize(new Object()));
  }

  @Test
  void deserializable_resolveClass() {
    var copier = new JavaSerializationCopier();
    var copy = copier.copy(ImmutableSet.of(), ClassLoader.getPlatformClassLoader());
    assertThat(copy).isInstanceOf(ImmutableSet.class);
  }

  @Test
  void deserializable_resolveProxyClass() {
    // a proxy's interfaces are resolved through resolveProxyClass, not resolveClass, so without
    // that override the supplied class loader is bypassed for the manager's own types
    var requested = new ArrayList<String>();
    var classLoader = new ClassLoader(getClass().getClassLoader()) {
      @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
        requested.add(name);
        return super.loadClass(name);
      }
    };
    var proxy = Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[] { SerializableGreeter.class }, new GreeterHandler());

    var copier = new JavaSerializationCopier();
    var copy = copier.copy(proxy, classLoader);

    assertThat(copy).isInstanceOf(SerializableGreeter.class);
    assertThat(((SerializableGreeter) copy).greet()).isEqualTo("hello");
    assertThat(requested).contains(SerializableGreeter.class.getName());
  }

  @Test
  void deserializable_resolveProxyClass_notVisible() {
    // an interface that the supplied class loader cannot see falls back to the stream's resolution
    var proxy = Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[] { SerializableGreeter.class }, new GreeterHandler());

    var copier = new JavaSerializationCopier();
    var copy = copier.copy(proxy, ClassLoader.getPlatformClassLoader());

    assertThat(copy).isInstanceOf(SerializableGreeter.class);
    assertThat(((SerializableGreeter) copy).greet()).isEqualTo("hello");
  }

  /** An interface for a serializable dynamic proxy. */
  @FunctionalInterface
  public interface SerializableGreeter extends Serializable {
    String greet();
  }

  /** A handler that is itself serializable, as a proxy is written with its handler. */
  @SuppressFBWarnings("DESERIALIZATION_GADGET")
  private static final class GreeterHandler implements InvocationHandler, Serializable {
    private static final long serialVersionUID = 1L;

    @SuppressFBWarnings("URV_INHERITED_METHOD_WITH_RELATED_TYPES")
    @Override public Object invoke(
        Object proxy, Method method, @Nullable Object @Nullable [] args) {
      switch (method.getName()) {
        case "hashCode": return System.identityHashCode(proxy);
        case "equals": return (proxy == requireNonNull(args)[0]);
        case "toString": return "greeter";
        default: return "hello";
      }
    }
  }

  @ParameterizedTest @MethodSource("copiers")
  void deserializable_badData(JavaSerializationCopier copier) {
    assertThrows(CacheException.class, () ->
        copier.deserialize(new byte[0],
            requireNonNull(Thread.currentThread().getContextClassLoader())));
  }

  @Test
  void deserializable_rejected() {
    ObjectInputFilter rejectAll = info -> ObjectInputFilter.Status.REJECTED;
    var copier = new JavaSerializationCopier(
        javaImmutableClasses(), javaDeepCopyStrategies(), rejectAll);
    assertThrows(CacheException.class, () ->
        copier.roundtrip(100, requireNonNull(Thread.currentThread().getContextClassLoader())));
  }

  @Test
  void deserializable_allowed() {
    ObjectInputFilter allowJavaLang = info -> {
      var clazz = info.serialClass();
      if (clazz == null) {
        return ObjectInputFilter.Status.ALLOWED;
      }
      return clazz.getName().startsWith("java.lang.")
          ? ObjectInputFilter.Status.ALLOWED
          : ObjectInputFilter.Status.REJECTED;
    };
    var copier = new JavaSerializationCopier(
        javaImmutableClasses(), javaDeepCopyStrategies(), allowJavaLang);
    assertThat(copier.roundtrip(100,
        requireNonNull(Thread.currentThread().getContextClassLoader()))).isEqualTo(100);
  }

  @Test
  void deserializable_classNotFound() {
    var copier = new JavaSerializationCopier() {
      @Override ObjectInputStream newInputStream(
          InputStream in, ClassLoader classLoader) throws IOException {
        return new ObjectInputStream(in) {
          @Override protected Class<?> resolveClass(ObjectStreamClass desc)
              throws ClassNotFoundException {
            throw new ClassNotFoundException();
          }
        };
      }
    };
    assertThrows(CacheException.class, () ->
        copier.roundtrip(100, requireNonNull(Thread.currentThread().getContextClassLoader())));
  }

  @ParameterizedTest @MethodSource("copiers")
  void mutable(Copier copier) {
    var ints = new ArrayList<>(Arrays.asList(0, 1, 2, 3, 4));
    var copied = copy(copier, ints);
    assertThat(copied).isNotSameInstanceAs(ints);
    assertThat(copied).containsExactlyElementsIn(ints).inOrder();
  }

  @Test
  void immutable() {
    String text = "test";
    assertThat(copy(new JavaSerializationCopier(), text)).isSameInstanceAs(text);
    assertThat(copy(new JavaSerializationCopier(), Month.JANUARY)).isSameInstanceAs(Month.JANUARY);
  }

  @Test
  void defaultConstructor() {
    var copier = new AbstractCopier<>() {
      @Override protected Object serialize(Object object) {
        throw new UnsupportedOperationException();
      }
      @Override protected Object deserialize(Object data, ClassLoader classLoader) {
        throw new UnsupportedOperationException();
      }
    };
    String text = "test";
    assertThat(copy(copier, text)).isSameInstanceAs(text);
  }

  @Test
  void canDeeplyCopy() {
    var copier = new JavaSerializationCopier();
    assertThat(copier.canDeeplyCopy(Object.class)).isFalse();
    for (var clazz : javaDeepCopyStrategies().keySet()) {
      assertThat(copier.canDeeplyCopy(clazz)).isTrue();
    }
  }

  @ParameterizedTest @MethodSource("copiers")
  @SuppressWarnings({"JavaUtilDate", "PMD.ReplaceJavaUtilDate", "UndefinedEquals"})
  void deepCopy_date(Copier copier) {
    var date = new Date();
    var copied = copy(copier, date);
    assertThat(copied).isNotSameInstanceAs(date);
    assertThat(copied).isEqualTo(date);
  }

  @ParameterizedTest @MethodSource("copiers")
  @SuppressWarnings({"JavaUtilDate", "PMD.ReplaceJavaUtilDate"})
  void deepCopy_calendar(Copier copier) {
    var calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), US);
    calendar.setTime(new Date());
    var copied = copy(copier, calendar);
    assertThat(copied).isNotSameInstanceAs(calendar);
    assertThat(copied).isEqualTo(calendar);
  }

  @ParameterizedTest @MethodSource("copiers")
  void array_primitive(Copier copier) {
    int[] ints = { 0, 1, 2, 3, 4 };
    var copied = copy(copier, ints);
    assertThat(copied).isNotSameInstanceAs(ints);
    assertThat(copied).isEqualTo(ints);
  }

  @ParameterizedTest @MethodSource("copiers")
  void array_immutable(Copier copier) {
    Integer[] ints = { 0, 1, 2, 3, 4 };
    var copied = copy(copier, ints);
    assertThat(copied).isNotSameInstanceAs(ints);
    assertThat(copied).asList().containsExactlyElementsIn(ints).inOrder();
  }

  @ParameterizedTest @MethodSource("copiers")
  void array_mutable(Copier copier) {
    Object[] array = { new ArrayList<>(List.of(0, 1, 2, 3, 4)) };
    var copied = copy(copier, array);
    assertThat(copied).isNotSameInstanceAs(array);
    assertThat(copied[0]).isNotSameInstanceAs(array[0]);
    assertThat(copied).asList().containsExactlyElementsIn(array).inOrder();
  }

  private static <T> T copy(Copier copier, T object) {
    return copier.copy(object, requireNonNull(Thread.currentThread().getContextClassLoader()));
  }

  static Stream<Copier> copiers() {
    return Stream.of(
        new JavaSerializationCopier(),
        new JavaSerializationCopier(Set.of(), Map.of()));
  }

  static Stream<Arguments> nullArgs() {
    return Stream.of(arguments(null, null), arguments(null, Map.of()), arguments(Set.of(), null));
  }
}
