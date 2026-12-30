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

import java.lang.invoke.MethodHandles;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;

import com.palantir.javapoet.ClassName;
import com.palantir.javapoet.ParameterSpec;
import com.palantir.javapoet.ParameterizedTypeName;
import com.palantir.javapoet.TypeName;
import com.palantir.javapoet.TypeVariableName;

/**
 * Shared constants for a code generation specification.
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
public final class Specifications {
  public static final String PACKAGE_NAME = Specifications.class.getPackageName();
  public static final String RETIRED_STRONG_KEY = "RETIRED_STRONG_KEY";
  public static final String RETIRED_WEAK_KEY = "RETIRED_WEAK_KEY";
  public static final String DEAD_STRONG_KEY = "DEAD_STRONG_KEY";
  public static final String DEAD_WEAK_KEY = "DEAD_WEAK_KEY";

  public static final TypeVariableName kTypeVar = TypeVariableName.get("K");
  public static final TypeVariableName vTypeVar = TypeVariableName.get("V");
  public static final TypeName kRefQueueType = ParameterizedTypeName.get(
      ClassName.get(ReferenceQueue.class), kTypeVar);
  public static final TypeName vRefQueueType = ParameterizedTypeName.get(
      ClassName.get(ReferenceQueue.class), vTypeVar);
  public static final ClassName nodeType = ClassName.get(PACKAGE_NAME, "Node");
  public static final TypeName lookupKeyType =
      ClassName.get(PACKAGE_NAME + ".References", "LookupKeyReference");
  public static final TypeName referenceType = ParameterizedTypeName.get(
      ClassName.get(Reference.class), kTypeVar);
  public static final TypeName referenceKeyType = ParameterizedTypeName.get(
      ClassName.get(PACKAGE_NAME + ".References", "WeakKeyReference"), kTypeVar);

  public static final ParameterSpec keyRefSpec =
      ParameterSpec.builder(Object.class, "keyReference").build();

  public static final ParameterSpec valueSpec = ParameterSpec.builder(vTypeVar, "value").build();
  public static final ParameterSpec valueRefQueueSpec =
      ParameterSpec.builder(vRefQueueType, "valueReferenceQueue").build();

  public static final TypeName METHOD_HANDLES = ClassName.get(MethodHandles.class);
  public static final TypeName LOOKUP = ClassName.get(MethodHandles.Lookup.class);

  public static final ParameterizedTypeName NODE_FACTORY = ParameterizedTypeName.get(
      ClassName.get(PACKAGE_NAME, "NodeFactory"), kTypeVar, vTypeVar);
  public static final TypeName NODE = ParameterizedTypeName.get(nodeType, kTypeVar, vTypeVar);

  private Specifications() {}
}
