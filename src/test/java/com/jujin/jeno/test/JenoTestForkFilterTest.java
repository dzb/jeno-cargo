package com.jujin.jeno.test;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit coverage for the fork's class/method pattern filter. */
class JenoTestForkFilterTest {

    @Test
    void emptyFilterAllowsEverything() {
        var filter = JenoTestFork.TestFilter.of(List.of(), List.of());
        assertFalse(filter.hasPatterns());
        assertTrue(filter.mayContainClass("demo.Any"));
        assertTrue(filter.classAllowed("demo.Any"));
        assertTrue(filter.allows("demo.Any", "method"));
    }

    @Test
    void classPatternsMatchSimpleQualifiedGlobsAndNestedClasses() {
        var simple = JenoTestFork.TestFilter.of(List.of("Tests"), List.of());
        assertTrue(simple.hasPatterns());
        assertTrue(simple.mayContainClass("demo.Tests"));
        assertTrue(simple.allows("demo.Tests", "one"));
        assertFalse(simple.mayContainClass("demo.Other"));
        assertFalse(simple.allows("demo.Other", "one"));

        var glob = JenoTestFork.TestFilter.of(List.of("*Tests"), List.of());
        assertTrue(glob.allows("demo.GoodTests", "x"));
        assertFalse(glob.allows("demo.Other", "x"));

        var qualified = JenoTestFork.TestFilter.of(List.of("demo.GoodTests"), List.of());
        assertTrue(qualified.allows("demo.GoodTests", "x"));
        assertFalse(qualified.allows("other.GoodTests", "x"));

        var nestedQualified = JenoTestFork.TestFilter.of(List.of("demo.Outer"), List.of());
        assertTrue(nestedQualified.allows("demo.Outer$Inner", "x"));
        assertTrue(nestedQualified.classAllowed("demo.Outer$Inner"));
        assertTrue(nestedQualified.allows("demo.Outer$Deep$Inner", "x"));

        var nestedSimple = JenoTestFork.TestFilter.of(List.of("Outer"), List.of());
        assertTrue(nestedSimple.allows("demo.Outer$Inner", "x"));
    }

    @Test
    void methodPatternsFilterWithinTheSelectedClass() {
        var filter = JenoTestFork.TestFilter.of(List.of("demo.GoodTests#one*"), List.of());
        assertTrue(filter.allows("demo.GoodTests", "one"));
        assertTrue(filter.allows("demo.GoodTests", "oneMore"));
        assertFalse(filter.allows("demo.GoodTests", "two"));
        assertTrue(filter.mayContainClass("demo.GoodTests"));
        assertFalse(filter.allows("demo.Other", "one"));
    }

    @Test
    void excludesOverrideIncludesAndDistinguishClassFromMethodPatterns() {
        var excludedClass = JenoTestFork.TestFilter.of(List.of(), List.of("demo.Slow*"));
        assertFalse(excludedClass.mayContainClass("demo.SlowTests"));
        assertTrue(excludedClass.mayContainClass("demo.GoodTests"));
        assertFalse(excludedClass.allows("demo.SlowTests", "x"));

        var excludedMethod = JenoTestFork.TestFilter.of(
                List.of("demo.Tests"), List.of("demo.Tests#two"));
        assertTrue(excludedMethod.classAllowed("demo.Tests"));
        assertTrue(excludedMethod.allows("demo.Tests", "one"));
        assertFalse(excludedMethod.allows("demo.Tests", "two"));

        var both = JenoTestFork.TestFilter.of(
                List.of("demo.*Tests"), List.of("demo.BadTests#slow"));
        assertTrue(both.allows("demo.BadTests", "fast"));
        assertFalse(both.allows("demo.BadTests", "slow"));
        assertFalse(both.allows("other.GoodTests", "fast"));
    }

    @Test
    void malformedPatternsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> JenoTestFork.TestFilter.of(List.of("#method"), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> JenoTestFork.TestFilter.of(List.of("demo.Tests#"), List.of()));
    }
}
