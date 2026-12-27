/*
 * Copyright 2026 Ben Manes. All Rights Reserved.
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

/** Maps a small logical key space to one key distribution for the entire input. */
enum FuzzKeys {
  /** Reuses the same boxed instances. */
  CACHED(0, 1),
  /** Uses equal but separately boxed keys outside the Integer cache. */
  DISTINCT(-1024, 1),
  /** Equal upper and lower halves put the keys in one bin after ConcurrentHashMap spreads them. */
  SAME_BIN(0x10001, 0x10001);

  private final int base;
  private final int stride;

  FuzzKeys(int base, int stride) {
    this.base = base;
    this.stride = stride;
  }

  int key(int index) {
    return base + (index * stride);
  }
}
