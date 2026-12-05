package com.jujin.jeno.cli;

import com.jujin.jeno.test.JenoTestFork;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ForkLifecycleTest {
    @TempDir Path project;
    private String output;

    private int run(String source, boolean blockReports) throws Exception {
        Path classes = Files.createDirectory(project.resolve("classes"));
        Path file = project.resolve("Example.java");
        Files.writeString(file, source);
        String cp = System.getProperty("java.class.path");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-cp", cp, "-d", classes.toString(), file.toString()));
        Path reports = project.resolve("results");
        if (blockReports) {
            Files.createFile(reports);
        }
        Path log = project.resolve("run.log");
        Process fork = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classes + java.io.File.pathSeparator + cp,
                JenoTestFork.class.getName(), classes.toString(), reports.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTrue(fork.waitFor(30, TimeUnit.SECONDS));
        output = Files.readString(log);
        return fork.exitValue();
    }

    private String report() throws Exception {
        return Files.readString(project.resolve("results/TEST-Example.xml"));
    }

    private String reportContaining(String fragment) throws Exception {
        try (var files = Files.list(project.resolve("results"))) {
            Path report = files.filter(path -> path.getFileName().toString().contains(fragment))
                    .findFirst().orElseThrow();
            return Files.readString(report);
        }
    }

    @Test void repeatedTestsAreDiscoveredWithoutAnOrdinaryTest() throws Exception {
        assertEquals(1, run("""
                class Example {
                    @org.junit.jupiter.api.RepeatedTest(2)
                    void broken() { throw new AssertionError("repeat"); }
                }
                """, false), output);
        assertTrue(report().contains("failures=\"2\""));
    }

    @Test void bothRunnersExecuteMethodsInTheSameClass() throws Exception {
        assertEquals(1, run("""
                class Example {
                    @com.jujin.jeno.test.JenoTest void first() {}
                    @org.junit.jupiter.api.Test void second() { throw new AssertionError("second"); }
                }
                """, false), output);
        assertTrue(report().contains("tests=\"2\""));
    }

    @Test void discoveryDoesNotInitializeUnusedHelpers() throws Exception {
        assertEquals(0, run("""
                class Helper {
                    static { if (System.nanoTime() != 0) throw new IllegalStateException("unused"); }
                }
                class Example { @org.junit.jupiter.api.Test void passes() {} }
                """, false), output);
        assertTrue(report().contains("tests=\"1\""));
    }

    @Test void teardownRunsAfterFailureAndRetainsThePrimaryCause() throws Exception {
        assertEquals(1, run("""
                class Example {
                    @com.jujin.jeno.test.JenoTest void fails() { throw new AssertionError("primary failure"); }
                    @com.jujin.jeno.test.JenoAfterEach void cleanup() { throw new AssertionError("cleanup failure"); }
                }
                """, false), output);
        String xml = report();
        assertTrue(xml.contains("primary failure"), xml);
        assertTrue(xml.contains("Suppressed: java.lang.AssertionError: cleanup failure"), xml);
    }

    @Test void containerFailuresAppearInResults() throws Exception {
        assertEquals(1, run("""
                class Example {
                    @org.junit.jupiter.api.BeforeAll static void setup() { throw new AssertionError("setup failed"); }
                    @org.junit.jupiter.api.Test void neverStarted() {}
                }
                """, false), output);
        assertTrue(report().contains("setup failed"));
    }

    @Test void testTemplateInvocationProviderRunsEveryInvocation() throws Exception {
        assertEquals(0, run("""
                class Example {
                    @org.junit.jupiter.api.TestTemplate
                    @org.junit.jupiter.api.extension.ExtendWith(Provider.class)
                    void template() {}

                    static class Provider implements
                            org.junit.jupiter.api.extension.TestTemplateInvocationContextProvider {
                        public boolean supportsTestTemplate(
                                org.junit.jupiter.api.extension.ExtensionContext context) {
                            return true;
                        }
                        public java.util.stream.Stream<
                                org.junit.jupiter.api.extension.TestTemplateInvocationContext>
                                provideTestTemplateInvocationContexts(
                                        org.junit.jupiter.api.extension.ExtensionContext context) {
                            return java.util.stream.Stream.of(context("one"), context("two"));
                        }
                        static org.junit.jupiter.api.extension.TestTemplateInvocationContext
                                context(String name) {
                            return new org.junit.jupiter.api.extension.TestTemplateInvocationContext() {
                                public String getDisplayName(int invocationIndex) {
                                    return name + "-" + invocationIndex;
                                }
                            };
                        }
                    }
                }
                """, false), output);
        assertTrue(report().contains("tests=\"2\""), report());
    }

    @Test void nestedClassesAreDiscoveredAndReported() throws Exception {
        assertEquals(0, run("""
                class Example {
                    @org.junit.jupiter.api.Nested
                    class Inner {
                        @org.junit.jupiter.api.Test void nested() {}
                    }
                }
                """, false), output);
        String xml = reportContaining("Inner");
        assertTrue(xml.contains("tests=\"1\""), xml);
        assertTrue(xml.contains("nested"), xml);
    }

    @Test void afterEachFailureIsReportedWithoutLosingTheTestCount() throws Exception {
        assertEquals(1, run("""
                class Example {
                    @org.junit.jupiter.api.Test void passes() {}
                    @org.junit.jupiter.api.AfterEach void cleanup() {
                        throw new AssertionError("after each failed");
                    }
                }
                """, false), output);
        String xml = report();
        assertTrue(xml.contains("tests=\"1\""), xml);
        assertTrue(xml.contains("after each failed"), xml);
    }

    @Test void afterAllFailureIsAContainerFailureInTheReport() throws Exception {
        assertEquals(1, run("""
                class Example {
                    @org.junit.jupiter.api.Test void passes() {}
                    @org.junit.jupiter.api.AfterAll static void cleanup() {
                        throw new AssertionError("after all failed");
                    }
                }
                """, false), output);
        String xml = report();
        assertTrue(xml.contains("passes()"), xml);
        assertTrue(xml.contains("failures=\"1\""), xml);
        assertTrue(xml.contains("after all failed"), xml);
    }

    @Test void testFactoryDynamicTestsAreCountedAndReported() throws Exception {
        assertEquals(0, run("""
                import java.util.stream.Stream;
                class Example {
                    @org.junit.jupiter.api.TestFactory
                    Stream<org.junit.jupiter.api.DynamicTest> factory() {
                        return Stream.of(
                            org.junit.jupiter.api.DynamicTest.dynamicTest("a", () -> {}),
                            org.junit.jupiter.api.DynamicTest.dynamicTest("b", () -> {}));
                    }
                }
                """, false), output);
        assertTrue(report().contains("tests=\"2\""), report());
    }

    @Test void disabledSuitesReportTheirSkippedChildren() throws Exception {
        assertEquals(0, run("""
                @org.junit.jupiter.api.Disabled class Example {
                    @org.junit.jupiter.api.Test void disabled() {}
                }
                """, false), output);
        assertTrue(report().contains("skipped=\"1\""));
    }

    @Test void requestedReportWriteFailureFailsTheRun() throws Exception {
        assertNotEquals(0, run("class Example { @org.junit.jupiter.api.Test void passes() {} }", true), output);
    }

    @Test void consoleTotalsIncludeSkippedCases() throws Exception {
        assertEquals(0, run("""
                class Example {
                    @org.junit.jupiter.api.Disabled @org.junit.jupiter.api.Test void skipped() {}
                    @org.junit.jupiter.api.Test void passes() {}
                }
                """, false), output);
        assertTrue(output.contains("tests: 2, passed: 1, failed: 0"), output);
    }
}
