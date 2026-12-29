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
package com.github.benmanes.caffeine.cache;

import static java.lang.invoke.ConstantBootstraps.fieldVarHandle;
import static java.util.Locale.US;
import static java.util.Objects.requireNonNull;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;

import org.jspecify.annotations.Nullable;

/**
 * Static utility methods and classes pertaining to weak and soft references.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
@SuppressWarnings({"EqualsWhichDoesntCheckParameterClass",
    "PMD.MissingStaticMethodInNonInstantiatableClass"})
final class References {

  private References() {}

  /** A weak or soft reference that includes the entry's key reference. */
  interface InternalReference<E> {

    /**
     * Returns this reference object's referent. If this reference object has been cleared, either
     * by the program or by the garbage collector, then this method returns {@code null}.
     *
     * @return The object to which this reference refers, or {@code null} if this reference object
     *         has been cleared
     */
    @Nullable E get();

    /**
     * Returns the key that is associated to the cache entry holding this reference. If the cache
     * holds keys strongly, this is that key instance. Otherwise, the cache holds keys weakly and
     * the {@link WeakKeyReference} is returned.
     *
     * @return the key that is associated to the cached entry
     */
    Object getKeyReference();

    /**
     * Returns {@code true} if the arguments is a {@linkplain InternalReference} that holds the
     * same element. A weakly or softly held element is compared using identity equality.
     *
     * @param object the reference object with which to compare
     * @return {@code true} if this object is the same as the argument; {@code false} otherwise
     */
    default boolean referenceEquals(@Nullable Object object) {
      if (object == this) {
        return true;
      } else if (object instanceof InternalReference<?>) {
        var element = get();
        var referent = (InternalReference<?>) object;
        return (element != null) && (element == referent.get());
      }
      return false;
    }

    /**
     * Returns {@code true} if the arguments is a {@linkplain InternalReference} that holds an
     * equivalent element as determined by {@link Object#equals}.
     *
     * @param object the reference object with which to compare
     * @return {@code true} if this object is equivalent by {@link Object#equals} as the argument;
     *         {@code false} otherwise
     */
    default boolean objectEquals(@Nullable Object object) {
      if (object == this) {
        return true;
      } else if (object instanceof InternalReference<?>) {
        var referent = (InternalReference<?>) object;
        var element = get();
        return (element != null) && element.equals(referent.get());
      }
      return false;
    }
  }

  private static boolean equalsReferent(Reference<?> self, Reference<?> other) {
    if (other == self) {
      return true;
    }
    Object element = self.get();
    return (element != null) && (element == other.get());
  }

  private static boolean equalsObjectReferent(Reference<?> self, Reference<?> other) {
    if (other == self) {
      return true;
    }
    Object element = self.get();
    return (element != null) && element.equals(other.get());
  }

  /**
   * A short-lived adapter used for looking up an entry in the cache where the keys are weakly held.
   * This {@linkplain InternalReference} implementation is not suitable for storing in the cache as
   * the key is strongly held.
   */
  static final class LookupKeyReference<K> implements InternalReference<K> {
    private final int hashCode;
    private final K key;

    public LookupKeyReference(K key) {
      this.hashCode = System.identityHashCode(key);
      this.key = requireNonNull(key);
    }

    @Override
    public K get() {
      return key;
    }

    @Override
    public Object getKeyReference() {
      return this;
    }

    @Override
    public boolean equals(@Nullable Object object) {
      return equalsRef(object);
    }

    private boolean equalsRef(@Nullable Object object) {
      if (object instanceof WeakKeyReference<?>) {
        return key == ((WeakKeyReference<?>) object).get();
      }
      return equalsFallback(object);
    }

    private boolean equalsFallback(@Nullable Object object) {
      return (object == this)
          || ((object instanceof InternalReference<?>)
              && (key == ((InternalReference<?>) object).get()));
    }

    @Override
    public int hashCode() {
      return hashCode;
    }

    @Override
    public String toString() {
      return String.format(US,
          "%s{key=%s, hashCode=%d}", getClass().getSimpleName(), get(), hashCode);
    }
  }

  /**
   * A short-lived adapter used for looking up an entry in the cache where the keys are weakly held.
   * This {@linkplain InternalReference} implementation is not suitable for storing in the cache as
   * the key is strongly held.
   */
  static final class LookupKeyEqualsReference<K> implements InternalReference<K> {
    private final int hashCode;
    private final K key;

    public LookupKeyEqualsReference(K key) {
      this.hashCode = key.hashCode();
      this.key = requireNonNull(key);
    }

    @Override
    public K get() {
      return key;
    }

    @Override
    public Object getKeyReference() {
      return this;
    }

    @Override
    public boolean equals(@Nullable Object object) {
      return equalsRef(object);
    }

    private boolean equalsRef(@Nullable Object object) {
      return (object instanceof WeakKeyEqualsReference<?>)
          ? key.equals(((WeakKeyEqualsReference<?>) object).get())
          : equalsFallback(object);
    }

    private boolean equalsFallback(@Nullable Object object) {
      return (object == this)
          || ((object instanceof InternalReference<?>)
              && key.equals(((InternalReference<?>) object).get()));
    }

    @Override
    public int hashCode() {
      return hashCode;
    }

    @Override
    public String toString() {
      return String.format(US,
          "%s{key=%s, hashCode=%d}", getClass().getSimpleName(), get(), hashCode);
    }
  }

  /**
   * The key in a cache that holds keys weakly. This class retains the key's identity hash code in
   * the advent that the key is reclaimed so that the entry can be removed from the cache in
   * constant time.
   */
  static class WeakKeyReference<K> extends WeakReference<K>
      implements InternalReference<K> {
    private final int hashCode;

    public WeakKeyReference(@Nullable K key, @Nullable ReferenceQueue<K> queue) {
      super(key, queue);
      hashCode = System.identityHashCode(key);
    }

    @Override
    public final Object getKeyReference() {
      return this;
    }

    @Override
    public final boolean equals(@Nullable Object object) {
      return equalsRef(object);
    }

    private boolean equalsRef(@Nullable Object object) {
      return (object instanceof WeakKeyReference<?>)
          ? equalsReferent(this, (WeakKeyReference<?>) object)
          : equalsFallback(object);
    }

    private boolean equalsFallback(@Nullable Object object) {
      if (object instanceof LookupKeyReference<?>) {
        K element = get();
        return (element != null) && (element == ((LookupKeyReference<?>) object).get());
      } else if (object instanceof InternalReference<?>) {
        K element = get();
        return (element != null) && (element == ((InternalReference<?>) object).get());
      }
      return false;
    }

    @Override
    public final int hashCode() {
      return hashCode;
    }

    @Override
    public final String toString() {
      return String.format(US,
          "%s{key=%s, hashCode=%d}", getClass().getSimpleName(), get(), hashCode);
    }
  }

  /**
   * The key in a cache that holds the key weakly and uses equals equivalence. This class retains
   * the key's hash code in the advent that the key is reclaimed so that the entry can be removed
   * from the cache in constant time.
   */
  static final class WeakKeyEqualsReference<K>
      extends WeakReference<K> implements InternalReference<K> {
    private final int hashCode;

    public WeakKeyEqualsReference(K key, @Nullable ReferenceQueue<K> queue) {
      super(key, queue);
      hashCode = key.hashCode();
    }

    @Override
    public Object getKeyReference() {
      return this;
    }

    @Override
    public boolean equals(@Nullable Object object) {
      return equalsRef(object);
    }

    private boolean equalsRef(@Nullable Object object) {
      return (object instanceof WeakKeyEqualsReference<?>)
          ? equalsObjectReferent(this, (WeakKeyEqualsReference<?>) object)
          : equalsFallback(object);
    }

    private boolean equalsFallback(@Nullable Object object) {
      if (object instanceof LookupKeyEqualsReference<?>) {
        K element = get();
        return (element != null) && element.equals(((LookupKeyEqualsReference<?>) object).get());
      } else if (object instanceof InternalReference<?>) {
        K element = get();
        return (element != null) && element.equals(((InternalReference<?>) object).get());
      }
      return false;
    }

    @Override
    public int hashCode() {
      return hashCode;
    }

    @Override
    public String toString() {
      return String.format(US,
          "%s{key=%s, hashCode=%d}", getClass().getSimpleName(), get(), hashCode);
    }
  }

  /**
   * The value in a cache that holds values weakly. This class retains a reference to the key in
   * the advent that the value is reclaimed so that the entry can be removed from the cache in
   * constant time.
   */
  static final class WeakValueReference<V> extends WeakReference<V>
      implements InternalReference<V> {
    private static final VarHandle KEY_REFERENCE = fieldVarHandle(MethodHandles.lookup(),
        "keyReference", VarHandle.class, WeakValueReference.class, Object.class);

    @SuppressWarnings({"FieldCanBeFinal", "FieldCanBeLocal", "FieldMayBeFinal",
        "PMD.ImmutableField", "unused", "UnusedVariable"})
    private Object keyReference;

    public WeakValueReference(Object keyReference,
        @Nullable V value, @Nullable ReferenceQueue<V> queue) {
      super(value, queue);
      this.keyReference = keyReference;
    }

    @Override
    public Object getKeyReference() {
      return KEY_REFERENCE.getOpaque(this);
    }

    public void setKeyReference(Object keyReference) {
      KEY_REFERENCE.setOpaque(this, keyReference);
    }

    @Override
    public boolean equals(@Nullable Object object) {
      return referenceEquals(object);
    }

    @Override
    public int hashCode() {
      V value = get();
      return (value == null) ? 0 : value.hashCode();
    }

    @Override
    public String toString() {
      return String.format(US, "%s{value=%s}", getClass().getSimpleName(), get());
    }
  }

  /**
   * The value in a cache that holds values softly. This class retains a reference to the key in
   * the advent that the value is reclaimed so that the entry can be removed from the cache in
   * constant time.
   */
  static final class SoftValueReference<V> extends SoftReference<V>
      implements InternalReference<V> {
    private static final VarHandle KEY_REFERENCE = fieldVarHandle(MethodHandles.lookup(),
        "keyReference", VarHandle.class, SoftValueReference.class, Object.class);

    @SuppressWarnings({"FieldCanBeFinal", "FieldCanBeLocal", "FieldMayBeFinal",
        "PMD.ImmutableField", "unused", "UnusedVariable"})
    private Object keyReference;

    public SoftValueReference(Object keyReference,
        @Nullable V value, @Nullable ReferenceQueue<V> queue) {
      super(value, queue);
      this.keyReference = keyReference;
    }

    @Override
    public Object getKeyReference() {
      return KEY_REFERENCE.getOpaque(this);
    }

    public void setKeyReference(Object keyReference) {
      KEY_REFERENCE.setOpaque(this, keyReference);
    }

    @Override
    public boolean equals(@Nullable Object object) {
      return referenceEquals(object);
    }

    @Override
    public int hashCode() {
      V value = get();
      return (value == null) ? 0 : value.hashCode();
    }

    @Override
    public String toString() {
      return String.format(US, "%s{value=%s}", getClass().getSimpleName(), get());
    }
  }
}
