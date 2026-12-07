/*
 * Copyright 2024 Ben Manes. All Rights Reserved.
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
package com.github.benmanes.caffeine.examples.indexable;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;

import com.github.benmanes.caffeine.examples.indexable.IndexedCacheTest.UserKey.UserById;
import com.github.benmanes.caffeine.examples.indexable.IndexedCacheTest.UserKey.UserByLogin;
import com.github.benmanes.caffeine.examples.indexable.IndexedCacheTest.UserKey.UserByPhone;
import com.google.common.testing.FakeTicker;

/**
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class IndexedCacheTest {
  private final Set<User> users = Set.of(
      new User(1, "john.doe", "+1 (555) 555-5555"),
      new User(2, "jane.doe", "+1 (777) 777-7777"));

  @Test
  void basicUsage() {
    var ticker = new FakeTicker();
    var cache = new IndexedCache.Builder<UserKey, User>()
        .addSecondaryKey(user -> new UserByLogin(user.login()))
        .addSecondaryKey(user -> new UserByPhone(user.phone()))
        .primaryKey(user -> new UserById(user.id()))
        .expireAfterWrite(Duration.ofMinutes(1))
        .ticker(ticker::read)
        .build(this::findUser);

    var johnById = cache.get(new UserById(1));
    assertThat(johnById).isNotNull();

    var johnByLogin = cache.get(new UserByLogin("john.doe"));
    assertThat(johnByLogin).isSameInstanceAs(johnById);

    var janeByLogin = cache.get(new UserByLogin("jane.doe"));
    assertThat(janeByLogin).isNotSameInstanceAs(johnById);

    assertThat(cache.store.asMap()).hasSize(2);
    assertThat(cache.indexes).hasSize(6);

    cache.invalidate(new UserByPhone("+1 (555) 555-5555"));
    assertThat(cache.getIfPresent(new UserByLogin("john.doe"))).isNull();

    assertThat(cache.store.asMap()).hasSize(1);
    assertThat(cache.indexes).hasSize(3);

    ticker.advance(Duration.ofHours(1));
    cache.store.cleanUp();

    assertThat(cache.store.asMap()).isEmpty();
    assertThat(cache.indexes).isEmpty();
  }

  @Test
  void duplicateSecondaryKey() {
    var cache = new IndexedCache.Builder<UserKey, User>()
        .addSecondaryKey(user -> new UserByLogin(user.login()))
        .addSecondaryKey(user -> new UserByPhone(user.phone()))
        .primaryKey(user -> new UserById(user.id()))
        .build(this::findUser);

    // Two users with different ids but the same login violate the unique-index contract; the
    // second put must fail fast rather than silently clobber the first entry's shared key
    cache.put(new User(1, "john.doe", "+1 (555) 555-5555"));
    assertThrows(IllegalStateException.class,
        () -> cache.put(new User(2, "john.doe", "+1 (777) 777-7777")));
  }

  @Test
  void replaceOntoConflictingKey_leavesIndexIntact() {
    var cache = new IndexedCache.Builder<UserKey, User>()
        .addSecondaryKey(user -> new UserByLogin(user.login()))
        .addSecondaryKey(user -> new UserByPhone(user.phone()))
        .primaryKey(user -> new UserById(user.id()))
        .build(this::findUser);

    cache.put(new User(1, "john.doe", "+1 (555) 555-5555"));
    cache.put(new User(2, "jane.doe", "+1 (777) 777-7777"));
    var storeBefore = Map.copyOf(cache.store.asMap());
    var indexesBefore = Map.copyOf(cache.indexes);

    // Re-putting user 1 with user 2's login must fail fast; because the guard runs before any
    // mutation, the rejected replace leaves both entries and every index key intact
    assertThrows(IllegalStateException.class,
        () -> cache.put(new User(1, "jane.doe", "+1 (555) 555-5555")));

    assertThat(cache.store.asMap()).isEqualTo(storeBefore);
    assertThat(cache.indexes).isEqualTo(indexesBefore);
  }

  @Test
  void get_loaderReturnsMisindexedValue_failsFast() {
    var cache = new IndexedCache.Builder<UserKey, User>()
        .addSecondaryKey(user -> new UserByLogin(user.login()))
        .addSecondaryKey(user -> new UserByPhone(user.phone()))
        .primaryKey(user -> new UserById(user.id()))
        .build(_ -> new User(1, "john.doe", "+1 (555) 555-5555"));

    // A loader that returns a value not indexed by the requested key would never populate that
    // key's mapping, silently reloading on every lookup; the get must fail fast instead
    assertThrows(IllegalStateException.class, () -> cache.get(new UserByLogin("ghost")));
    assertThat(cache.getIfPresent(new UserByLogin("ghost"))).isNull();
  }

  @Test
  void builder_reusedAfterBuild_doesNotAlterTheCache() {
    var builder = new IndexedCache.Builder<UserKey, User>()
        .primaryKey(user -> new UserById(user.id()))
        .addSecondaryKey(user -> new UserByLogin(user.login()));
    var cache = builder.build(this::findUser);
    builder.addSecondaryKey(user -> new UserByPhone(user.phone()));

    assertThat(cache.indexers).hasSize(2);
    assertThat(cache.get(new UserById(1))).isNotNull();
    assertThrows(IllegalStateException.class,
        () -> cache.get(new UserByPhone("+1 (555) 555-5555")));
  }

  @Test
  void get_absent_indexesValueOnce() {
    var invocations = new AtomicInteger();
    var cache = new IndexedCache.Builder<UserKey, User>()
        .addSecondaryKey(user -> new UserByLogin(user.login()))
        .addSecondaryKey(user -> new UserByPhone(user.phone()))
        .primaryKey(user -> {
          invocations.incrementAndGet();
          return new UserById(user.id());
        })
        .build(this::findUser);

    // The indexers are supplied by the caller, so a load must not derive the index twice
    assertThat(cache.get(new UserByLogin("john.doe"))).isNotNull();
    assertThat(invocations.get()).isEqualTo(1);
  }

  @Test
  void invalidate_expired_releasesKeys() {
    var ticker = new FakeTicker();
    var cache = new IndexedCache.Builder<UserKey, User>()
        .addSecondaryKey(user -> new UserByLogin(user.login()))
        .primaryKey(user -> new UserById(user.id()))
        .expireAfterWrite(Duration.ofMinutes(1))
        .ticker(ticker::read)
        .build(this::findUser);

    // Invalidating an entry that expired before maintenance removed it must still release its
    // keys, so a new user may take the login at once
    cache.put(new User(1, "john.doe", "+1 (555) 555-5555"));
    ticker.advance(Duration.ofHours(1));
    cache.invalidate(new UserByLogin("john.doe"));

    var user = new User(3, "john.doe", "+1 (999) 999-9999");
    cache.put(user);
    assertThat(cache.getIfPresent(new UserByLogin("john.doe"))).isSameInstanceAs(user);
  }

  /** Returns the user found in the system of record. */
  private User findUser(UserKey key) {
    Predicate<User> predicate = switch (key) {
      case UserById(int id) -> user -> user.id() == id;
      case UserByLogin(var login) -> user -> user.login().equals(login);
      case UserByPhone(var phone) -> user -> user.phone().equals(phone);
    };
    return users.stream().filter(predicate).findAny().orElse(null);
  }

  sealed interface UserKey permits UserById, UserByLogin, UserByPhone {
    record UserByLogin(String login) implements UserKey {}
    record UserByPhone(String phone) implements UserKey {}
    record UserById(int id) implements UserKey {}
  }
  record User(int id, String login, String phone) {}
}
