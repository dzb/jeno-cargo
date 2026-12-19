package com.jujin.jeno.test;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.AnnotationSupport;
import org.junit.platform.commons.support.HierarchyTraversalMode;
import org.junit.platform.commons.support.ReflectionSupport;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The test bootstrap that runs in a forked JVM — jeno test forks a new JVM
 * with the test classpath and invokes this class. The forked JVM's classpath
 * IS the test classpath: test classes, code under test, closure jars, and
 * the junit toolchain. No jeno process classes leak in, so there are no
 * classloader identity issues.
 *
 * <p>Supports two runners:
 * <ul>
 *   <li>{@code @JenoTest} — built-in, zero-dep, failures are any thrown exception</li>
 *   <li>JUnit Jupiter ({@code org.junit.jupiter.api.Test}) — via the Platform Launcher</li>
 * </ul>
 *
 * <p>Usage: {@code java -cp <test-cp> com.jujin.jeno.test.JenoTestFork <test-classes-dir>
 * [<results-dir>]}. With a results directory it also writes one surefire-shaped
 * {@code TEST-<class>.xml} per class.
 * Exit code: 0 = all passed, 1 = any failure.
 */
public final class JenoTestFork {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: JenoTestFork <test-classes-dir>");
            System.exit(2);
        }
        Path testClasses = Path.of(args[0]);
        Path resultsDir = args.length > 1 ? Path.of(args[1]) : null;
        List<String> includeTags = new ArrayList<>();
        List<String> excludeTags = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--include-tag" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("Jeno: --include-tag needs a tag");
                        System.exit(2);
                    }
                    includeTags.add(args[++i]);
                }
                case "--exclude-tag" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("Jeno: --exclude-tag needs a tag");
                        System.exit(2);
                    }
                    excludeTags.add(args[++i]);
                }
                default -> {
                    System.err.println("Jeno: unknown test fork argument '" + args[i] + "'");
                    System.exit(2);
                }
            }
        }

        List<Class<?>> mjTests = new ArrayList<>();
        List<Class<?>> jupiterTests = new ArrayList<>();

        try (Stream<Path> stream = Files.walk(testClasses)) {
            for (Path classFile : stream.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".class"))
                    .filter(path -> !path.getFileName().toString().contains("$"))
                    .toList()) {
                String binary = testClasses.relativize(classFile).toString()
                        .replace(java.io.File.separatorChar, '.')
                        .replaceAll("\\.class$", "");
                try {
                    Class<?> loaded = Class.forName(binary, false, JenoTestFork.class.getClassLoader());
                    if (hasAnnotation(loaded, JenoTest.class)) {
                        mjTests.add(loaded);
                    }
                    if (!Modifier.isAbstract(loaded.getModifiers()) && isJupiterCandidate(loaded)) {
                        jupiterTests.add(loaded);
                    }
                } catch (ClassNotFoundException | NoClassDefFoundError ignored) {
                    // companion class or unresolvable — skip
                }
            }
        }

        int passed = 0;
        int failed = 0;
        List<TestReports.Case> cases = new ArrayList<>();

        // ---- @JenoTest runner ----
        for (Class<?> testClass : mjTests) {
            for (Method test : annotated(testClass, JenoTest.class)) {
                String name = testClass.getName() + "." + test.getName();
                long started = System.nanoTime();
                try {
                    test.setAccessible(true);
                    var ctor = testClass.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    Object instance = ctor.newInstance();
                    runCase(testClass, instance, test);
                    passed++;
                    cases.add(new TestReports.Case(testClass.getName(), test.getName(),
                            System.nanoTime() - started, null, false));
                    System.out.println("  ok  " + name);
                } catch (Throwable failure) {
                    failed++;
                    Throwable cause = unwrapInvocation(failure);
                    // a failing @JenoBeforeEach belongs to this case, not the suite
                    cases.add(new TestReports.Case(testClass.getName(), test.getName(),
                            System.nanoTime() - started, cause, false));
                    System.out.println("  FAIL " + name + ": " + cause);
                }
            }
        }

        // ---- JUnit Platform runner ----
        if (!jupiterTests.isEmpty()) {
            try {
                List<DiscoverySelector> selectors = new ArrayList<>();
                for (Class<?> type : jupiterTests) {
                    selectors.add(DiscoverySelectors.selectClass(type));
                }
                LauncherDiscoveryRequestBuilder requestBuilder =
                        LauncherDiscoveryRequestBuilder.request()
                                .selectors(selectors);
                List<org.junit.platform.engine.Filter<?>> filters = new ArrayList<>();
                if (!includeTags.isEmpty()) {
                    filters.add(TagFilter.includeTags(includeTags.toArray(String[]::new)));
                }
                if (!excludeTags.isEmpty()) {
                    filters.add(TagFilter.excludeTags(excludeTags.toArray(String[]::new)));
                }
                if (!filters.isEmpty()) {
                    requestBuilder.filters(filters.toArray(org.junit.platform.engine.Filter<?>[]::new));
                }
                LauncherDiscoveryRequest request = requestBuilder.build();
                SummaryGeneratingListener listener = new SummaryGeneratingListener();
                XmlListener reporter = new XmlListener(cases);
                LauncherFactory.create().execute(request, listener, reporter);

                var summary = listener.getSummary();
                summary.getFailures().forEach(failure ->
                        System.out.println("  FAIL " + failure.getTestIdentifier().getDisplayName()
                                + ": " + failure.getException()));
                passed += (int) summary.getTestsSucceededCount();
                failed += (int) summary.getTotalFailureCount();
            } catch (NoClassDefFoundError missing) {
                reportMissingJunitRuntime(missing);
                System.exit(1);
            }
        }
        long skipped = cases.stream().filter(TestReports.Case::skipped).count();

        if (resultsDir != null) {
            try {
                TestReports.write(resultsDir, cases);
            } catch (IOException e) {
                System.err.println("Jeno: cannot write test reports to " + resultsDir
                        + " — " + e.getMessage());
                System.exit(1);
            }
        }

        System.out.println("tests: " + (passed + failed + skipped) + ", passed: " + passed
                + ", failed: " + failed + ", skipped: " + skipped);
        System.exit(failed > 0 ? 1 : 0);
    }

    private static boolean isJupiterCandidate(Class<?> type) {
        return AnnotationSupport.isAnnotated(type, Testable.class)
                || !AnnotationSupport.findAnnotatedMethods(type, Testable.class,
                        HierarchyTraversalMode.TOP_DOWN).isEmpty()
                || !ReflectionSupport.findNestedClasses(type, nested ->
                        AnnotationSupport.isAnnotated(nested, org.junit.jupiter.api.Nested.class)).isEmpty();
    }

    /**
     * A project that declares junit-jupiter-api in jeno.lock owns its JUnit
     * version, so jeno does not inject the built-in toolchain. The Jupiter
     * aggregator omits the platform launcher; explain the missing runtime
     * instead of leaking a raw NoClassDefFoundError.
     */
    private static void reportMissingJunitRuntime(NoClassDefFoundError missing) {
        System.err.println("Jeno: JUnit Jupiter tests need a complete JUnit runtime on the test classpath");
        System.err.println("Jeno:   missing class: " + missing.getMessage());
        System.err.println("Jeno:   when jeno.lock declares org.junit.jupiter:junit-jupiter-api, "
                + "the project owns the JUnit version and jeno skips its built-in toolchain");
        System.err.println("Jeno:   add \"org.junit.platform:junit-platform-launcher\" and "
                + "\"org.junit.jupiter:junit-jupiter-engine\" to [deps-dev] at matching versions, "
                + "then run jeno lock");
    }

    private static Throwable unwrapInvocation(Throwable failure) {
        return failure instanceof InvocationTargetException e ? e.getTargetException() : failure;
    }

    private static void runCase(Class<?> type, Object instance, Method test) throws Throwable {
        Throwable failure = null;
        try {
            for (Method before : annotated(type, JenoBeforeEach.class)) {
                before.setAccessible(true);
                before.invoke(instance);
            }
            test.invoke(instance);
        } catch (Throwable e) {
            failure = unwrapInvocation(e);
        }
        for (Method after : annotated(type, JenoAfterEach.class)) {
            try {
                after.setAccessible(true);
                after.invoke(instance);
            } catch (Throwable e) {
                Throwable cleanup = unwrapInvocation(e);
                if (failure == null) {
                    failure = cleanup;
                } else if (failure != cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Per-test results for the XML report. The summary listener only counts;
     * this one keeps one entry per test, with the throwable and skip state.
     */
    private static final class XmlListener implements TestExecutionListener {
        private final List<TestReports.Case> cases;
        private TestPlan plan;
        private final java.util.Map<String, Long> started = new java.util.HashMap<>();

        XmlListener(List<TestReports.Case> cases) {
            this.cases = cases;
        }

        @Override
        public void testPlanExecutionStarted(TestPlan plan) {
            this.plan = plan;
        }

        @Override
        public void executionStarted(TestIdentifier identifier) {
            if (identifier.isTest()) {
                started.put(identifier.getUniqueId(), System.nanoTime());
            }
        }

        @Override
        public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
            if (!identifier.isTest()) {
                if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                    cases.add(new TestReports.Case(className(identifier), identifier.getDisplayName(),
                            durationOf(identifier), result.getThrowable().orElseThrow(), false));
                }
                return;
            }
            String className = className(identifier);
            long duration = durationOf(identifier);
            switch (result.getStatus()) {
                case SUCCESSFUL -> cases.add(new TestReports.Case(className,
                        identifier.getDisplayName(), duration, null, false));
                case FAILED -> cases.add(new TestReports.Case(className,
                        identifier.getDisplayName(), duration,
                        result.getThrowable().orElse(null), false));
                case ABORTED -> cases.add(new TestReports.Case(className,
                        identifier.getDisplayName(), duration, null, true));
            }
        }

        @Override
        public void executionSkipped(TestIdentifier identifier, String reason) {
            if (identifier.isTest()) {
                recordSkip(identifier);
            } else {
                plan.getDescendants(identifier).stream().filter(TestIdentifier::isTest)
                        .forEach(this::recordSkip);
            }
        }

        private void recordSkip(TestIdentifier identifier) {
            cases.add(new TestReports.Case(className(identifier), identifier.getDisplayName(),
                    durationOf(identifier), null, true));
        }

        private long durationOf(TestIdentifier identifier) {
            Long start = started.remove(identifier.getUniqueId());
            return start == null ? 0L : System.nanoTime() - start;
        }

        private static String className(TestIdentifier identifier) {
            var source = identifier.getSource();
            if (source.isPresent()) {
                if (source.get() instanceof MethodSource method) {
                    return method.getClassName();
                }
                if (source.get() instanceof ClassSource type) {
                    return type.getClassName();
                }
            }
            return identifier.getDisplayName();
        }
    }

    private static boolean hasAnnotation(Class<?> type, Class<? extends java.lang.annotation.Annotation> annotation) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.isAnnotationPresent(annotation)) {
                return true;
            }
        }
        return false;
    }

    private static List<Method> annotated(Class<?> type, Class<? extends java.lang.annotation.Annotation> annotation) {
        List<Method> found = new ArrayList<>();
        for (Method method : type.getDeclaredMethods()) {
            if (method.isAnnotationPresent(annotation)) {
                found.add(method);
            }
        }
        // declared order is not specified; the report is diffed between runs
        found.sort(java.util.Comparator.comparing(Method::getName));
        return found;
    }
}
