package com.jujin.jeno.test;

import org.junit.platform.engine.FilterResult;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.commons.annotation.Testable;
import org.junit.platform.commons.support.AnnotationSupport;
import org.junit.platform.commons.support.HierarchyTraversalMode;
import org.junit.platform.commons.support.ReflectionSupport;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.PostDiscoveryFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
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
 * [<results-dir>] [options]}. With a results directory it also writes one
 * surefire-shaped {@code TEST-<class>.xml} per class.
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
        List<String> includeTests = new ArrayList<>();
        List<String> excludeTests = new ArrayList<>();
        int rerunFailing = 0;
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
                case "--test" -> {
                    if (i + 1 >= args.length || args[i + 1].isBlank()) {
                        System.err.println("Jeno: --test needs a class or Class#method pattern");
                        System.exit(2);
                    }
                    includeTests.add(args[++i]);
                }
                case "--exclude-test" -> {
                    if (i + 1 >= args.length || args[i + 1].isBlank()) {
                        System.err.println("Jeno: --exclude-test needs a class or Class#method pattern");
                        System.exit(2);
                    }
                    excludeTests.add(args[++i]);
                }
                case "--rerun-failing" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("Jeno: --rerun-failing needs a count");
                        System.exit(2);
                    }
                    try {
                        rerunFailing = Integer.parseInt(args[++i]);
                    } catch (NumberFormatException e) {
                        rerunFailing = -1;
                    }
                    if (rerunFailing < 0 || rerunFailing > 10) {
                        System.err.println("Jeno: --rerun-failing must be between 0 and 10");
                        System.exit(2);
                    }
                }
                default -> {
                    System.err.println("Jeno: unknown test fork argument '" + args[i] + "'");
                    System.exit(2);
                }
            }
        }
        TestFilter filter;
        try {
            filter = TestFilter.of(includeTests, excludeTests);
        } catch (IllegalArgumentException e) {
            System.err.println("Jeno: " + e.getMessage());
            System.exit(2);
            return;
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
                if (!filter.mayContainClass(binary)) {
                    continue;
                }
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
                if (!filter.allows(testClass.getName(), test.getName())) {
                    continue;
                }
                String name = testClass.getName() + "." + test.getName();
                boolean passedEventually = false;
                Throwable lastFailure = null;
                long totalNanos = 0;
                int maxAttempts = 1 + rerunFailing;
                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    long started = System.nanoTime();
                    try {
                        test.setAccessible(true);
                        var ctor = testClass.getDeclaredConstructor();
                        ctor.setAccessible(true);
                        Object instance = ctor.newInstance();
                        runCase(testClass, instance, test);
                        passedEventually = true;
                        totalNanos += System.nanoTime() - started;
                        break;
                    } catch (Throwable failure) {
                        totalNanos += System.nanoTime() - started;
                        Throwable cause = unwrapInvocation(failure);
                        lastFailure = cause;
                        if (attempt < maxAttempts) {
                            System.out.println("  RETRY " + name + " (attempt " + (attempt + 1)
                                    + "/" + maxAttempts + "): " + cause);
                        }
                    }
                }
                if (passedEventually) {
                    passed++;
                    cases.add(new TestReports.Case(testClass.getName(), test.getName(),
                            totalNanos, null, false));
                    System.out.println("  ok  " + name);
                } else {
                    failed++;
                    cases.add(new TestReports.Case(testClass.getName(), test.getName(),
                            totalNanos, lastFailure, false));
                    System.out.println("  FAIL " + name + ": " + lastFailure);
                }
            }
        }

        // ---- JUnit Platform runner ----
        if (!jupiterTests.isEmpty()) {
            List<DiscoverySelector> initial = new ArrayList<>();
            for (Class<?> type : jupiterTests) {
                initial.add(DiscoverySelectors.selectClass(type));
            }
            Map<String, TestReports.Case> jupiterCases = new LinkedHashMap<>();
            Map<String, RetryTarget> failedTargets = new LinkedHashMap<>();
            try {
                runJupiter(initial, includeTags, excludeTags, filter, jupiterCases,
                        failedTargets);
                int round = 0;
                while (!failedTargets.isEmpty() && round < rerunFailing) {
                    round++;
                    Map<String, RetryTarget> pending = new LinkedHashMap<>(failedTargets);
                    System.out.println("  retrying " + pending.size()
                            + " failed test(s) (attempt " + (round + 1) + "/"
                            + (rerunFailing + 1) + ")");
                    List<DiscoverySelector> selectors = new ArrayList<>();
                    for (Map.Entry<String, RetryTarget> entry : pending.entrySet()) {
                        RetryTarget target = entry.getValue();
                        if (target.container()) {
                            jupiterCases.remove(entry.getKey());
                        }
                        if (!selectors.contains(target.selector())) {
                            selectors.add(target.selector());
                        }
                    }
                    Map<String, RetryTarget> roundFailed = new LinkedHashMap<>();
                    runJupiter(selectors, includeTags, excludeTags, filter, jupiterCases,
                            roundFailed);
                    Map<String, RetryTarget> next = new LinkedHashMap<>();
                    for (Map.Entry<String, RetryTarget> entry : pending.entrySet()) {
                        TestReports.Case current = jupiterCases.get(entry.getKey());
                        if (current != null && current.failure() == null) {
                            continue;  // passed on this retry (or was skipped)
                        }
                        next.put(entry.getKey(),
                                roundFailed.getOrDefault(entry.getKey(), entry.getValue()));
                    }
                    failedTargets = next;
                }
            } catch (NoClassDefFoundError missing) {
                reportMissingJunitRuntime(missing);
                System.exit(1);
            }
            for (TestReports.Case testCase : jupiterCases.values()) {
                cases.add(testCase);
                if (testCase.skipped()) {
                    continue;
                }
                if (testCase.failure() != null) {
                    failed++;
                    System.out.println("  FAIL " + testCase.className() + "."
                            + testCase.name() + ": " + testCase.failure());
                } else {
                    passed++;
                }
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

    private static void runJupiter(List<DiscoverySelector> selectors,
                                   List<String> includeTags, List<String> excludeTags,
                                   TestFilter filter,
                                   Map<String, TestReports.Case> cases,
                                   Map<String, RetryTarget> failed) {
        LauncherDiscoveryRequestBuilder requestBuilder =
                LauncherDiscoveryRequestBuilder.request().selectors(selectors);
        List<org.junit.platform.engine.Filter<?>> filters = new ArrayList<>();
        if (!includeTags.isEmpty()) {
            filters.add(TagFilter.includeTags(includeTags.toArray(String[]::new)));
        }
        if (!excludeTags.isEmpty()) {
            filters.add(TagFilter.excludeTags(excludeTags.toArray(String[]::new)));
        }
        if (filter.hasPatterns()) {
            filters.add((PostDiscoveryFilter) descriptor -> {
                TestSource source = descriptor.getSource().orElse(null);
                if (source instanceof MethodSource method) {
                    return filter.allows(method.getClassName(), method.getMethodName())
                            ? FilterResult.included("matches test filter")
                            : FilterResult.excluded("filtered out by test pattern");
                }
                if (source instanceof ClassSource type) {
                    return filter.classAllowed(type.getClassName())
                            ? FilterResult.included("class matches test filter")
                            : FilterResult.excluded("filtered out by test pattern");
                }
                return FilterResult.included("container");
            });
        }
        if (!filters.isEmpty()) {
            requestBuilder.filters(filters.toArray(org.junit.platform.engine.Filter<?>[]::new));
        }
        LauncherDiscoveryRequest request = requestBuilder.build();
        XmlListener reporter = new XmlListener(cases, failed);
        LauncherFactory.create().execute(request, reporter);
    }

    /** One class/method glob pattern; {@code #} splits class from method. */
    static final class TestFilter {

        private record Spec(String rawClass, Pattern classPattern, boolean qualified,
                            String rawMethod, Pattern methodPattern) {
            boolean matchesClass(String className) {
                if (classPattern.matcher(className).matches()) {
                    return true;
                }
                if (!qualified && classPattern.matcher(simpleName(className)).matches()) {
                    return true;
                }
                // A @Nested test class is named Outer$Inner; a pattern for the
                // enclosing class still owns its nested descriptors.
                String enclosing = enclosingName(className, qualified);
                while (enclosing != null) {
                    if (classPattern.matcher(enclosing).matches()) {
                        return true;
                    }
                    enclosing = enclosingName(enclosing, qualified);
                }
                return false;
            }

            private String enclosingName(String className, boolean qualified) {
                int dollar = className.lastIndexOf('$');
                if (dollar <= 0) {
                    return null;
                }
                String outer = className.substring(0, dollar);
                if (qualified) {
                    return outer;
                }
                int dot = outer.lastIndexOf('.');
                return dot < 0 ? outer : outer.substring(dot + 1);
            }

            boolean matches(String className, String methodName) {
                if (!matchesClass(className)) {
                    return false;
                }
                return methodPattern == null || methodPattern.matcher(methodName).matches();
            }

            boolean hasMethod() {
                return methodPattern != null;
            }
        }

        private final List<Spec> includes;
        private final List<Spec> excludes;

        private TestFilter(List<Spec> includes, List<Spec> excludes) {
            this.includes = List.copyOf(includes);
            this.excludes = List.copyOf(excludes);
        }

        static TestFilter of(List<String> includePatterns, List<String> excludePatterns) {
            List<Spec> includes = new ArrayList<>();
            for (String pattern : includePatterns) {
                includes.add(parse(pattern));
            }
            List<Spec> excludes = new ArrayList<>();
            for (String pattern : excludePatterns) {
                excludes.add(parse(pattern));
            }
            return new TestFilter(includes, excludes);
        }

        private static Spec parse(String pattern) {
            int hash = pattern.indexOf('#');
            String rawClass = hash < 0 ? pattern : pattern.substring(0, hash);
            String rawMethod = hash < 0 ? null : pattern.substring(hash + 1);
            if (rawClass.isBlank() || (rawMethod != null && rawMethod.isBlank())) {
                throw new IllegalArgumentException("test pattern '" + pattern
                        + "' must be ClassName or ClassName#method");
            }
            return new Spec(rawClass, glob(rawClass), rawClass.contains("."),
                    rawMethod, rawMethod == null ? null : glob(rawMethod));
        }

        private static Pattern glob(String glob) {
            StringBuilder regex = new StringBuilder();
            for (char c : glob.toCharArray()) {
                if (c == '*') {
                    regex.append(".*");
                } else {
                    regex.append(Pattern.quote(String.valueOf(c)));
                }
            }
            return Pattern.compile(regex.toString());
        }

        boolean hasPatterns() {
            return !includes.isEmpty() || !excludes.isEmpty();
        }

        /** Whether a class could contain matching tests (class-level patterns only). */
        boolean mayContainClass(String className) {
            return classAllowed(className);
        }

        boolean classAllowed(String className) {
            if (!includes.isEmpty()
                    && includes.stream().noneMatch(spec -> spec.matchesClass(className))) {
                return false;
            }
            return excludes.stream().noneMatch(spec ->
                    !spec.hasMethod() && spec.matchesClass(className));
        }

        boolean allows(String className, String methodName) {
            if (!includes.isEmpty()
                    && includes.stream().noneMatch(spec -> spec.matches(className, methodName))) {
                return false;
            }
            return excludes.stream()
                    .noneMatch(spec -> spec.matches(className, methodName));
        }

        private static String simpleName(String className) {
            int dot = className.lastIndexOf('.');
            return dot < 0 ? className : className.substring(dot + 1);
        }
    }

    private record RetryTarget(DiscoverySelector selector, boolean container) {
        static RetryTarget of(TestIdentifier identifier) {
            TestSource source = identifier.getSource().orElse(null);
            if (source instanceof ClassSource type) {
                return new RetryTarget(DiscoverySelectors.selectClass(type.getClassName()), true);
            }
            if (source instanceof MethodSource method) {
                return new RetryTarget(DiscoverySelectors.selectMethod(
                        method.getClassName(), method.getMethodName()), false);
            }
            return new RetryTarget(
                    DiscoverySelectors.selectUniqueId(identifier.getUniqueId()),
                    !identifier.isTest());
        }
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
     * Entries are keyed by unique id so a retried test replaces its earlier
     * result instead of being counted twice.
     */
    private static final class XmlListener implements TestExecutionListener {
        private final Map<String, TestReports.Case> cases;
        private final Map<String, RetryTarget> failed;
        private TestPlan plan;
        private final Map<String, Long> started = new java.util.HashMap<>();

        XmlListener(Map<String, TestReports.Case> cases, Map<String, RetryTarget> failed) {
            this.cases = cases;
            this.failed = failed;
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
            String key = identifier.getUniqueId();
            if (!identifier.isTest()) {
                if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                    cases.put(key, new TestReports.Case(className(identifier),
                            identifier.getDisplayName(), durationOf(identifier),
                            result.getThrowable().orElse(null), false));
                    failed.put(key, RetryTarget.of(identifier));
                }
                return;
            }
            String className = className(identifier);
            long duration = durationOf(identifier);
            switch (result.getStatus()) {
                case SUCCESSFUL -> {
                    cases.put(key, new TestReports.Case(className,
                            identifier.getDisplayName(), duration, null, false));
                    failed.remove(key);
                }
                case FAILED -> {
                    cases.put(key, new TestReports.Case(className,
                            identifier.getDisplayName(), duration,
                            result.getThrowable().orElse(null), false));
                    failed.put(key, RetryTarget.of(identifier));
                }
                case ABORTED -> {
                    cases.put(key, new TestReports.Case(className,
                            identifier.getDisplayName(), duration, null, true));
                    failed.remove(key);
                }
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
            String key = identifier.getUniqueId();
            cases.putIfAbsent(key, new TestReports.Case(className(identifier),
                    identifier.getDisplayName(), durationOf(identifier), null, true));
            failed.remove(key);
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
