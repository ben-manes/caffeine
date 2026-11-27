/*
 * Copyright 2025 Ben Manes. All Rights Reserved.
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

import org.jetbrains.lincheck.LincheckSettings;
import org.jetbrains.lincheck.LincheckSettings.ScenarioGeneration;
import org.jetbrains.lincheck.LincheckSettings.TestingStrategy;

/**
 * The Lincheck test options. The default configuration allows for quick sanity testing and can be
 * overridden using system properties,
 * <p>
 * <code>lincheck.[modelChecking, stress].[randomScenarios, invocationsPerIteration]</code>
 *
 * @author ben.manes@gmail.com (Ben Manes)
 */
final class LincheckOptions {
  /** The number of different scenarios. */
  public final int randomScenarios;
  /** How deeply each scenario is tested. */
  public final int invocationsPerIteration;

  private final TestingStrategy strategy;

  private LincheckOptions(TestingStrategy strategy,
      int randomScenarios, int invocationsPerIteration) {
    this.invocationsPerIteration = invocationsPerIteration;
    this.randomScenarios = randomScenarios;
    this.strategy = strategy;
  }

  /**
   * For checking linearizability with bounded model checking. Unlike stress testing, this
   * approach can also provide a trace of an incorrect execution. However, it uses sequential
   * consistency model, so it cannot find any low-level bugs (e.g., missing 'volatile'), and thus,
   * it is recommended to have both test modes.
   */
  public static LincheckOptions modelChecking() {
    return new LincheckOptions(new TestingStrategy.ModelChecking(),
        Integer.getInteger(propertyName("modelChecking", "randomScenarios"), 25),
        Integer.getInteger(propertyName("modelChecking", "invocationsPerIteration"), 400));
  }

  /** For checking linearizability with stress testing. */
  public static LincheckOptions stress() {
    return new LincheckOptions(new TestingStrategy.Stress(),
        Integer.getInteger(propertyName("stress", "randomScenarios"), 30),
        Integer.getInteger(propertyName("stress", "invocationsPerIteration"), 3_000));
  }

  /** Returns the settings for checking a test class's annotated operations. */
  public LincheckSettings settings() {
    return new LincheckSettings()
        .strategy(strategy)
        .scenarioGeneration(new ScenarioGeneration()
            .invocationsPerScenario(invocationsPerIteration)
            .randomScenarios(randomScenarios)
            .printExecutionScenarios(false));
  }

  private static String propertyName(String strategy, String option) {
    return "lincheck." + strategy + "." + option;
  }
}
