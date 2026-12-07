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
package com.github.benmanes.caffeine.jcache.configuration;

import static com.github.benmanes.caffeine.jcache.JCacheFixture.nullRef;
import static com.github.benmanes.caffeine.jcache.configuration.TypesafeConfigurator.configSource;
import static com.google.common.truth.Truth.assertThat;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.cache.CacheException;
import javax.cache.configuration.CompleteConfiguration;
import javax.cache.configuration.Factory;
import javax.cache.configuration.FactoryBuilder;
import javax.cache.expiry.Duration;
import javax.cache.expiry.EternalExpiryPolicy;
import javax.cache.expiry.ExpiryPolicy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.github.benmanes.caffeine.jcache.JCacheFixture;
import com.github.benmanes.caffeine.jcache.configuration.TypesafeConfigurator.Configurator;
import com.google.common.collect.Iterables;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class TypesafeConfigurationTest {
  static final ConfigSource defaultConfigSource = configSource();

  @AfterEach
  void afterEach() {
    TypesafeConfigurator.setConfigSource(defaultConfigSource);
    TypesafeConfigurator.setFactoryCreator(FactoryBuilder::factoryOf);
  }

  @Test
  void setConfigSource_supplier() {
    Config config = Mockito.mock();
    TypesafeConfigurator.setConfigSource(() -> config);
    assertThat(configSource()).isNotSameInstanceAs(defaultConfigSource);
    assertThat(configSource().get(Mockito.mock(), Mockito.mock())).isSameInstanceAs(config);

    Supplier<Config> supplier = nullRef();
    assertThrows(NullPointerException.class, () -> TypesafeConfigurator.setConfigSource(supplier));
  }

  @Test
  void setConfigSource_function() {
    Config config = nullRef();
    TypesafeConfigurator.setConfigSource((uri, loader) -> config);
    assertThat(configSource()).isNotSameInstanceAs(defaultConfigSource);

    ConfigSource source = nullRef();
    assertThrows(NullPointerException.class, () -> TypesafeConfigurator.setConfigSource(source));
  }

  @Test
  void configSource_null() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThrows(NullPointerException.class, () -> configSource().get(nullRef(), nullRef()));
    assertThrows(NullPointerException.class, () -> configSource().get(nullRef(), classloader));
    assertThrows(NullPointerException.class, () -> configSource().get(URI.create(""), nullRef()));
  }

  @Test
  void configSource_load() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThat(configSource().get(URI.create(getClass().getSimpleName()), classloader))
        .isSameInstanceAs(ConfigFactory.load());
    assertThat(configSource().get(URI.create(getClass().getName()), classloader))
        .isSameInstanceAs(ConfigFactory.load());
    assertThat(configSource().get(URI.create("rmi:/abc"), classloader))
        .isSameInstanceAs(ConfigFactory.load());
    assertThat(ConfigFactory.load().hasPath("caffeine.jcache.default.key-type")).isTrue();
    assertThat(ConfigFactory.load().hasPath("caffeine.jcache.test-cache")).isTrue();
  }

  @Test
  void configSource_jar_present() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var inferred = configSource().get(URI.create("extra.properties"), classloader);
    assertThat(inferred.getInt("caffeine.jcache.jar.policy.maximum.size")).isEqualTo(500);
    assertThat(inferred.hasPath("caffeine.jcache.default.key-type")).isTrue();
    assertThat(inferred.hasPath("caffeine.jcache.test-cache")).isFalse();

    var explicit = configSource().get(getJarResource("extra.properties"), classloader);
    assertThat(explicit.getInt("caffeine.jcache.jar.policy.maximum.size")).isEqualTo(500);
    assertThat(explicit.hasPath("caffeine.jcache.default.key-type")).isTrue();
    assertThat(explicit.hasPath("caffeine.jcache.test-cache")).isFalse();
  }

  @Test
  void configSource_jar_absent() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThrows(ConfigException.IO.class, () ->
        configSource().get(URI.create("extra-absent.conf"), classloader));

    var explicit = getJarResource("extra.properties").toString()
        .replace("extra.properties", "extra-absent.conf");
    assertThrows(ConfigException.IO.class, () ->
        configSource().get(URI.create(explicit), classloader));
  }

  @Test
  void configSource_jar_invalid() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThrows(ConfigException.Parse.class, () ->
        configSource().get(URI.create("extra-invalid.conf"), classloader));

    assertThrows(ConfigException.BadPath.class, () ->
        configSource().get(URI.create("jar:invalid"), classloader));

    var explicit = getJarResource("extra-invalid.conf");
    assertThrows(ConfigException.Parse.class, () -> configSource().get(explicit, classloader));
  }

  @Test
  void configSource_classpath_present() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var inferred = configSource().get(URI.create("custom.properties"), classloader);
    assertThat(inferred.getInt("caffeine.jcache.classpath.policy.maximum.size")).isEqualTo(500);
    assertThat(inferred.hasPath("caffeine.jcache.default.key-type")).isTrue();
    assertThat(inferred.hasPath("caffeine.jcache.test-cache")).isFalse();

    var explicit = configSource().get(URI.create("classpath:custom.properties"), classloader);
    assertThat(explicit.getInt("caffeine.jcache.classpath.policy.maximum.size")).isEqualTo(500);
    assertThat(explicit.hasPath("caffeine.jcache.default.key-type")).isTrue();
    assertThat(explicit.hasPath("caffeine.jcache.test-cache")).isFalse();
  }

  @Test
  void configSource_classpath_absent() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThrows(ConfigException.IO.class, () ->
        configSource().get(URI.create("absent.conf"), classloader));
    assertThrows(ConfigException.IO.class, () ->
        configSource().get(URI.create("classpath:absent.conf"), classloader));
    assertThrows(ConfigException.IO.class, () ->
        configSource().get(URI.create("classpath:custom.properties"), new ClassLoader(null) {}));
  }

  @Test
  void configSource_classpath_invalid() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThrows(ConfigException.Parse.class, () ->
        configSource().get(URI.create("invalid.conf"), classloader));
    assertThrows(ConfigException.Parse.class, () ->
        configSource().get(URI.create("classpath:invalid.conf"), classloader));
  }

  @Test
  void configSource_file() throws URISyntaxException {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var resource = requireNonNull(getClass().getResource("/custom.properties"));
    var config = configSource().get(resource.toURI(), classloader);
    assertThat(config.getInt("caffeine.jcache.classpath.policy.maximum.size")).isEqualTo(500);
    assertThat(config.hasPath("caffeine.jcache.default.key-type")).isTrue();
    assertThat(config.hasPath("caffeine.jcache.test-cache")).isFalse();
  }

  @Test
  void configSource_substitution() throws URISyntaxException {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var classpath = configSource().get(
        URI.create("classpath:custom-substitution.conf"), classloader);
    assertThat(classpath.getInt("caffeine.jcache.substitution.policy.maximum.size"))
        .isEqualTo(1000);

    var file = requireNonNull(getClass().getResource("/custom-substitution.conf")).toURI();
    var config = configSource().get(file, classloader);
    assertThat(config.getInt("caffeine.jcache.substitution.policy.maximum.size")).isEqualTo(1000);
  }

  @Test
  void configSource_file_absent() {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    assertThrows(ConfigException.IO.class, () ->
        configSource().get(URI.create("file:/absent.conf"), classloader));
  }

  @Test
  void configSource_file_invalid() throws URISyntaxException {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var file = requireNonNull(getClass().getResource("/invalid.conf")).toURI();
    assertThrows(ConfigException.Parse.class, () -> configSource().get(file, classloader));
  }

  @Test
  void configSource_file_notAbsolute_throwsConfigException() {
    // A non-absolute file: URI makes new File(uri) throw IllegalArgumentException, which must
    // surface as a ConfigException (like the jar: branch's MalformedURLException) rather than
    // escape uncaught from getCache or createCache, far from its cause
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var error = assertThrows(ConfigException.BadPath.class, () ->
        configSource().get(URI.create("file:relative.conf"), classloader));
    assertThat(error).hasCauseThat().isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void defaults() {
    CaffeineConfiguration<Integer, Integer> defaults =
        TypesafeConfigurator.defaults(ConfigFactory.load());
    assertThat(defaults.getKeyType()).isEqualTo(Object.class);
    assertThat(defaults.getValueType()).isEqualTo(Object.class);
    assertThat(defaults.getExecutorFactory().create()).isEqualTo(ForkJoinPool.commonPool());
    assertThat(defaults.getMaximumSize()).hasValue(500);
  }

  @Test
  void cacheNames() {
    assertThat(TypesafeConfigurator.cacheNames(ConfigFactory.empty())).isEmpty();

    var names = TypesafeConfigurator.cacheNames(ConfigFactory.load());
    assertThat(names).containsExactly("osgi-cache", "invalid-cache", "derived-cache",
        "test-cache", "test-cache-2", "test-cache-3", "test-cache-4", "guice");
  }

  @Test
  void cacheNames_unsetDefinition() {
    // a null overrides an inherited definition to unset it, so the name is no longer a cache
    var config = ConfigFactory.parseString("caffeine.jcache.test-cache = null")
        .withFallback(ConfigFactory.load());
    assertThat(TypesafeConfigurator.cacheNames(config)).doesNotContain("test-cache");
    assertThat(TypesafeConfigurator.from(config, "test-cache")).isEmpty();
  }

  @Test
  void from_dottedCacheName() {
    // a cache name is an opaque identifier, so a dotted name is a single quoted key rather than a
    // nested path; otherwise cacheNames() enumerates a cache that from() cannot resolve
    var config = ConfigFactory.parseString(
        "caffeine.jcache { \"com.example.Foo\" { policy.maximum.size = 123 } }")
        .withFallback(ConfigFactory.load());

    assertThat(TypesafeConfigurator.cacheNames(config)).contains("com.example.Foo");

    var cacheConfig = TypesafeConfigurator.from(config, "com.example.Foo");
    assertThat(cacheConfig).isPresent();
    assertThat(cacheConfig.orElseThrow().getMaximumSize()).hasValue(123);
  }

  @Test
  void from_malformedListenerPath_throwsCacheException() {
    // a malformed setting fails the cache's configuration rather than hiding the cache
    var config = ConfigFactory.parseString(
        "caffeine.jcache { malformed { listeners = [\"a..b\"] } }")
        .withFallback(ConfigFactory.load());

    var error = assertThrows(CacheException.class,
        () -> TypesafeConfigurator.from(config, "malformed"));
    assertThat(error).hasCauseThat().isInstanceOf(ConfigException.BadPath.class);
  }

  @Test
  void from_listenerWithoutFlags() {
    // the flags default to false, as shown in reference.conf, rather than being required
    var config = ConfigFactory.parseString("caffeine.jcache {"
        + " listeners.minimal.class = " + TestCacheEntryListener.class.getName()
        + ", minimal-listener.listeners = [caffeine.jcache.listeners.minimal] }")
        .withFallback(ConfigFactory.load());

    var cacheConfig = TypesafeConfigurator.from(config, "minimal-listener").orElseThrow();
    var listener = requireNonNull(Iterables.getOnlyElement(
        cacheConfig.getCacheEntryListenerConfigurations()));
    assertThat(listener.getCacheEntryListenerFactory().create())
        .isInstanceOf(TestCacheEntryListener.class);
    assertThat(listener.getCacheEntryEventFilterFactory()).isNull();
    assertThat(listener.isOldValueRequired()).isFalse();
    assertThat(listener.isSynchronous()).isFalse();
  }

  @Test
  void from_negativeDuration_throwsConfigException() {
    // new Duration(...) throws IllegalArgumentException for a negative amount, which must
    // surface as a ConfigException like other malformed settings rather than an unadapted IAE
    var config = ConfigFactory.parseString(
        "caffeine.jcache { negative-duration { policy.lazy-expiration.creation = -5s } }")
        .withFallback(ConfigFactory.load());

    var error = assertThrows(CacheException.class,
        () -> TypesafeConfigurator.from(config, "negative-duration"));
    assertThat(error).hasCauseThat().isInstanceOf(ConfigException.BadValue.class);
  }

  @Test
  void from_maximumSizeAndWeight_throwsIllegalArgument() {
    // maximum.size and maximum.weight are mutually exclusive; the prior behavior deferred this
    // to Caffeine's builder at getCache time, surfacing an unhelpful ISE with no cache name.
    // Consistent with the sibling maximumWeight-without-weigher case, this is not wrapped in
    // CacheException.
    var config = ConfigFactory.parseString(
        "caffeine.jcache { conflicting { policy.maximum { size = 10, weight = 20 } } }")
        .withFallback(ConfigFactory.load());

    var error = assertThrows(IllegalArgumentException.class,
        () -> TypesafeConfigurator.from(config, "conflicting"));
    assertThat(error).hasMessageThat().contains("conflicting");
  }

  @Test
  void isSet_customized_null() {
    Config root = Mockito.mock();
    Config merged = Mockito.mock();
    Config customized = Mockito.mock();
    when(merged.hasPath(anyString())).thenReturn(true);
    when(customized.withFallback(any())).thenReturn(merged);
    when(customized.getIsNull(anyString())).thenReturn(true);
    when(customized.hasPathOrNull(anyString())).thenReturn(true);
    when(root.getConfig(anyString())).thenReturn(customized);

    var configurator = new Configurator<>(root, "cache");
    configurator.addExecutor();
    verify(customized).hasPathOrNull(anyString());
    verify(merged, never()).getString("executor");
  }

  @Test
  void illegalPath() {
    assertThat(TypesafeConfigurator.from(ConfigFactory.load(), "#")).isEmpty();
  }

  @Test
  void from_reservedName() {
    // the default template and the listener catalog are configured sections, not caches
    assertThat(TypesafeConfigurator.from(ConfigFactory.load(), "default")).isEmpty();
    assertThat(TypesafeConfigurator.from(ConfigFactory.load(), "listeners")).isEmpty();
  }

  @Test
  void invalidCache() {
    assertThrows(IllegalStateException.class, () ->
        TypesafeConfigurator.from(ConfigFactory.load(), "invalid-cache"));
  }

  @Test
  void resolvesTypesViaContextClassLoader() {
    Config config = ConfigFactory.load();
    var original = requireNonNull(Thread.currentThread().getContextClassLoader());
    var recording = new RecordingClassLoader(original);
    Thread.currentThread().setContextClassLoader(recording);
    try {
      var configuration = TypesafeConfigurator.from(config, "test-cache-2").orElseThrow();
      assertThat(recording.loaded).contains(configuration.getKeyType().getName());
      assertThat(recording.loaded).contains(configuration.getValueType().getName());
    } finally {
      Thread.currentThread().setContextClassLoader(original);
    }
  }

  @Test
  void resolvesTypesWithNullContextClassLoader() {
    // A null thread-context classloader (e.g. under the bootstrap loader) falls back to the loader
    // that defined the configurator, so the key and value types still resolve.
    Config config = ConfigFactory.parseString("caffeine.jcache.app-types.key-type = "
        + TestCacheLoader.class.getName()).withFallback(ConfigFactory.load());
    var original = requireNonNull(Thread.currentThread().getContextClassLoader());
    Thread.currentThread().setContextClassLoader(null);
    try {
      var configuration = TypesafeConfigurator.from(config, "app-types").orElseThrow();
      assertThat(configuration.getKeyType()).isEqualTo(TestCacheLoader.class);
      assertThat(configuration.getValueType()).isEqualTo(Object.class);
    } finally {
      Thread.currentThread().setContextClassLoader(original);
    }
  }

  @Test
  void from_userTemplate_composesViaSubstitution() {
    CaffeineConfiguration<String, Integer> cache = TypesafeConfigurator
        .<String, Integer>from(ConfigFactory.load(), "derived-cache").orElseThrow();
    assertThat(cache.getMaximumSize()).hasValue(1234);
    assertThat(cache.getKeyType()).isEqualTo(String.class);
  }

  @Test
  void cache1() {
    Optional<CaffeineConfiguration<Integer, Integer>> config =
        TypesafeConfigurator.from(ConfigFactory.load(), "test-cache");
    assertThat(config).isEqualTo(
        TypesafeConfigurator.from(ConfigFactory.load(), "test-cache"));
    checkTestCache(config.orElseThrow());
  }

  @Test
  void cache2() {
    Optional<CaffeineConfiguration<Integer, Integer>> config1 =
        TypesafeConfigurator.from(ConfigFactory.load(), "test-cache");
    Optional<CaffeineConfiguration<Integer, Integer>> config2 =
        TypesafeConfigurator.from(ConfigFactory.load(), "test-cache-2");
    assertThat(config1).isNotEqualTo(config2);

    var config = config2.orElseThrow();
    assertThat(config.getKeyType()).isAssignableTo(String.class);
    assertThat(config.getValueType()).isAssignableTo(Integer.class);
    assertThat(config.isNativeStatisticsEnabled()).isFalse();
    assertThat(config.getExpiryPolicyFactory().create().getExpiryForAccess()).isNull();
    assertThat(config.getExpiryFactory().orElseThrow().create()).isInstanceOf(TestExpiry.class);
    assertThat(config.getExecutorFactory().create()).isEqualTo(ForkJoinPool.commonPool());
    assertThat(config.getCacheWriter()).isNull();
  }

  @Test
  void cache3() {
    Optional<CaffeineConfiguration<Integer, Integer>> config3 =
        TypesafeConfigurator.from(ConfigFactory.load(), "test-cache-3");

    var config = config3.orElseThrow();
    assertThat(config.getKeyType()).isAssignableTo(String.class);
    assertThat(config.getValueType()).isAssignableTo(Integer.class);
    var listener = requireNonNull(Iterables.getOnlyElement(
        config.getCacheEntryListenerConfigurations()));
    assertThat(listener.isSynchronous()).isTrue();
    assertThat(listener.isOldValueRequired()).isFalse();
    assertThat(config.getExpiryPolicyFactory().create()).isInstanceOf(EternalExpiryPolicy.class);
  }

  @Test
  void cache4() {
    Optional<CaffeineConfiguration<Integer, Integer>> config4 =
        TypesafeConfigurator.from(ConfigFactory.load(), "test-cache-4");

    var config = config4.orElseThrow();
    var expiry = config.getExpiryPolicyFactory().create();
    assertThat(expiry.getExpiryForCreation()).isEqualTo(Duration.ETERNAL);
    assertThat(expiry.getExpiryForUpdate()).isEqualTo(Duration.FIVE_MINUTES);
    assertThat(expiry.getExpiryForAccess()).isEqualTo(Duration.TEN_MINUTES);
    assertThat(config.isStatisticsEnabled()).isTrue();
    assertThat(config.isManagementEnabled()).isFalse();
    assertThat(config.isNativeStatisticsEnabled()).isTrue();
    var listener = requireNonNull(Iterables.getOnlyElement(
        config.getCacheEntryListenerConfigurations()));
    assertThat(listener.isSynchronous()).isFalse();
    assertThat(listener.isOldValueRequired()).isTrue();
  }

  @Test
  void variableExpiry_usesFactoryCreator() {
    var calls = new ArrayList<String>();
    TypesafeConfigurator.setFactoryCreator(new FactoryCreator() {
      @Override public <T> Factory<T> factoryOf(String className) {
        calls.add(className);
        return FactoryBuilder.factoryOf(className);
      }
    });
    var config = TypesafeConfigurator.from(ConfigFactory.load(), "test-cache-2").orElseThrow();
    assertThat(config.getExpiryFactory().orElseThrow().create()).isInstanceOf(TestExpiry.class);
    assertThat(calls).contains(TestExpiry.class.getName());
  }

  @Test
  void weigher_usesFactoryCreator() {
    var calls = new ArrayList<String>();
    TypesafeConfigurator.setFactoryCreator(new FactoryCreator() {
      @Override public <T> Factory<T> factoryOf(String className) {
        calls.add(className);
        return FactoryBuilder.factoryOf(className);
      }
    });
    var config = TypesafeConfigurator.from(ConfigFactory.load(), "test-cache").orElseThrow();
    assertThat(config.getWeigherFactory().orElseThrow().create()).isInstanceOf(TestWeigher.class);
    assertThat(calls).contains(TestWeigher.class.getName());
  }

  @Test
  void getCache() {
    try (var fixture = JCacheFixture.builder().build();
         var cache = requireNonNull(fixture.cacheManager().getCache("test-cache"))) {
      @SuppressWarnings("unchecked")
      var config = cache.getConfiguration(CaffeineConfiguration.class);
      checkTestCache(config);
    }
  }

  private static URI getJarResource(String resourceName) {
    var classloader = requireNonNull(Thread.currentThread().getContextClassLoader());
    var url = classloader.getResource(resourceName);
    assertThat(url).isNotNull();

    var uri = URI.create(url.toString());
    assumeTrue(Objects.equals(uri.getScheme(), "jar"),
        "This test must be run through the build system");
    return uri;
  }

  static void checkTestCache(CaffeineConfiguration<?, ?> config) {
    checkStoreByValue(config);
    checkListener(config);

    assertThat(config.getKeyType()).isEqualTo(Object.class);
    assertThat(config.getValueType()).isEqualTo(Object.class);
    assertThat(config.getExecutorFactory().create()).isInstanceOf(TestExecutor.class);
    assertThat(config.getSchedulerFactory().create()).isInstanceOf(TestScheduler.class);
    assertThat(config.getCacheWriter()).isInstanceOf(TestCacheWriter.class);
    assertThat(requireNonNull(config.getCacheLoaderFactory()).create())
        .isInstanceOf(TestCacheLoader.class);
    assertThat(config.isReadThrough()).isTrue();
    assertThat(config.isWriteThrough()).isTrue();
    assertThat(config.isNativeStatisticsEnabled()).isTrue();
    assertThat(config.isStatisticsEnabled()).isTrue();
    assertThat(config.isManagementEnabled()).isTrue();

    checkSize(config);
    checkRefresh(config);
    checkLazyExpiration(config);
    checkEagerExpiration(config);
  }

  static void checkStoreByValue(CaffeineConfiguration<?, ?> config) {
    assertThat(config.isStoreByValue()).isTrue();
    assertThat(config.getCopierFactory().create()).isInstanceOf(TestCopier.class);
  }

  static void checkListener(CompleteConfiguration<?, ?> config) {
    var listener = requireNonNull(Iterables.getOnlyElement(
        config.getCacheEntryListenerConfigurations()));
    assertThat(listener.getCacheEntryListenerFactory().create())
        .isInstanceOf(TestCacheEntryListener.class);
    assertThat(listener.getCacheEntryEventFilterFactory().create())
        .isInstanceOf(TestCacheEntryEventFilter.class);
    assertThat(listener.isSynchronous()).isTrue();
    assertThat(listener.isOldValueRequired()).isTrue();
  }

  static void checkLazyExpiration(CompleteConfiguration<?, ?> config) {
    ExpiryPolicy expiry = config.getExpiryPolicyFactory().create();
    assertThat(expiry.getExpiryForCreation()).isEqualTo(Duration.ONE_MINUTE);
    assertThat(expiry.getExpiryForUpdate()).isEqualTo(Duration.FIVE_MINUTES);
    assertThat(expiry.getExpiryForAccess()).isEqualTo(Duration.TEN_MINUTES);
  }

  static void checkEagerExpiration(CaffeineConfiguration<?, ?> config) {
    assertThat(config.getExpireAfterWrite()).hasValue(TimeUnit.MINUTES.toNanos(1));
    assertThat(config.getExpireAfterAccess()).hasValue(TimeUnit.MINUTES.toNanos(5));
  }

  static void checkRefresh(CaffeineConfiguration<?, ?> config) {
    assertThat(config.getRefreshAfterWrite()).hasValue(TimeUnit.SECONDS.toNanos(30));
  }

  static void checkSize(CaffeineConfiguration<?, ?> config) {
    assertThat(config.getMaximumSize()).isEmpty();
    assertThat(config.getMaximumWeight()).hasValue(1_000L);
    assertThat(config.getWeigherFactory().orElseThrow().create()).isInstanceOf(TestWeigher.class);
  }

  @Test
  void from_malformedSetting() {
    // A parser-typed failure would escape createCache/getCache uncaught, so it is reported as the
    // specification's configuration failure type instead
    var config = ConfigFactory
        .parseString("caffeine.jcache.malformed.policy.maximum.size = abc")
        .withFallback(ConfigFactory.load());

    var error = assertThrows(CacheException.class,
        () -> TypesafeConfigurator.from(config, "malformed"));
    assertThat(error).hasCauseThat().isInstanceOf(ConfigException.class);
    assertThat(error).hasMessageThat().contains("malformed");
  }

  @Test
  void defaults_malformedSetting() {
    var config = ConfigFactory
        .parseString("caffeine.jcache.default.policy.maximum.size = abc")
        .withFallback(ConfigFactory.load());

    var error = assertThrows(CacheException.class, () -> TypesafeConfigurator.defaults(config));
    assertThat(error).hasCauseThat().isInstanceOf(ConfigException.class);
  }

  @Test
  void cacheNames_malformed() {
    var config = ConfigFactory.parseString("caffeine.jcache = 1");

    var error = assertThrows(CacheException.class, () -> TypesafeConfigurator.cacheNames(config));
    assertThat(error).hasCauseThat().isInstanceOf(ConfigException.class);
  }

  /** Records the names it is asked to load and delegates resolution to its parent. */
  private static final class RecordingClassLoader extends ClassLoader {
    final List<String> loaded = new ArrayList<>();

    RecordingClassLoader(ClassLoader parent) {
      super(parent);
    }
    @Override protected Class<?> loadClass(String name, boolean resolve)
        throws ClassNotFoundException {
      loaded.add(name);
      return super.loadClass(name, resolve);
    }
  }
}
