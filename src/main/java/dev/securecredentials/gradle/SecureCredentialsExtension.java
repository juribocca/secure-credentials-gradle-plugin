package dev.securecredentials.gradle;

import groovy.lang.Closure;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import javax.lang.model.SourceVersion;
import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Project;

/** Declares the destinations for credentials used by the build. */
public final class SecureCredentialsExtension {
    private final Project project;
    private final Android android = new Android();
    private boolean androidConfigured;

    SecureCredentialsExtension(Project project) {
        this.project = project;
    }

    public void android(Action<? super Android> configure) {
        if (!project.getPluginManager().hasPlugin("com.android.application")
                && !project.getPluginManager().hasPlugin("com.android.library")) {
            throw new GradleException("secureCredentials.android requires an Android application or library plugin.");
        }
        configure.execute(android);
        if (!androidConfigured) {
            AndroidCredentialsIntegration.configure(project, android);
            androidConfigured = true;
        }
    }

    public void android(Closure<?> configure) {
        android(target -> configureClosure(configure, target));
    }

    private static void configureClosure(Closure<?> closure, Object target) {
        Closure<?> configured = closure.rehydrate(target, closure.getOwner(), closure.getThisObject());
        configured.setResolveStrategy(Closure.DELEGATE_FIRST);
        if (configured.getMaximumNumberOfParameters() == 0) {
            configured.call();
        } else {
            configured.call(target);
        }
    }

    public static final class Android {
        private final List<Rule> rules = new ArrayList<>();

        boolean has(Predicate<Destinations> destination) {
            return rules.stream().anyMatch(rule -> destination.test(rule.entries()));
        }

        public void variant(String name, Action<? super Destinations> configure) {
            register(Kind.VARIANT, name, null, configure);
        }

        public void variant(String name, Closure<?> configure) {
            variant(name, target -> configureClosure(configure, target));
        }

        public void buildType(String name, Action<? super Destinations> configure) {
            register(Kind.BUILD_TYPE, name, null, configure);
        }

        public void buildType(String name, Closure<?> configure) {
            buildType(name, target -> configureClosure(configure, target));
        }

        public void flavor(String dimension, String name, Action<? super Destinations> configure) {
            if (dimension.isBlank()) {
                throw new GradleException("An Android flavor selector requires a dimension.");
            }
            register(Kind.FLAVOR, name, dimension, configure);
        }

        public void flavor(String dimension, String name, Closure<?> configure) {
            flavor(dimension, name, target -> configureClosure(configure, target));
        }

        public void allVariants(Action<? super Destinations> configure) {
            register(Kind.ALL, "*", null, configure);
        }

        public void allVariants(Closure<?> configure) {
            allVariants(target -> configureClosure(configure, target));
        }

        private void register(Kind kind, String name, String dimension, Action<? super Destinations> configure) {
            if (name.isBlank()) {
                throw new GradleException("An Android credential selector requires a name.");
            }
            Destinations entries = new Destinations();
            configure.execute(entries);
            rules.add(new Rule(kind, name, dimension, entries));
        }

        Destinations forVariant(String name, String buildType, Map<String, String> flavors) {
            Destinations result = new Destinations();
            for (Rule rule : rules) {
                boolean matches = switch (rule.kind()) {
                    case VARIANT -> rule.name().equals(name);
                    case BUILD_TYPE -> rule.name().equals(buildType);
                    case FLAVOR -> rule.name().equals(flavors.get(rule.dimension()));
                    case ALL -> true;
                };
                if (matches) {
                    rule.entries().fields.forEach(result::buildConfigField);
                    rule.entries().strings.forEach((key, secret) -> result.resValue("string", key, secret));
                    rule.entries().assets.forEach(result::asset);
                    rule.entries().headers.forEach(result::nativeHeader);
                }
            }
            return result;
        }

        private enum Kind { VARIANT, BUILD_TYPE, FLAVOR, ALL }

        private record Rule(Kind kind, String name, String dimension, Destinations entries) {}
    }

    public static final class Destinations {
        final Map<String, String> fields = new LinkedHashMap<>();
        final Map<String, String> strings = new LinkedHashMap<>();
        final Map<String, String> assets = new LinkedHashMap<>();
        final Map<String, String> headers = new LinkedHashMap<>();

        public void buildConfigField(String name, String secret) {
            if (!SourceVersion.isIdentifier(name) || SourceVersion.isKeyword(name)) {
                throw new GradleException("Invalid Android BuildConfig field name.");
            }
            add(fields, name, secret);
        }

        public void resValue(String type, String name, String secret) {
            if (!"string".equals(type) || !name.matches("[a-z][a-z0-9_]*")) {
                throw new GradleException("Only Android string resources with a valid resource name are supported.");
            }
            add(strings, name, secret);
        }

        /** Adds an entry to the generated secure-credentials.properties asset. */
        public void asset(String property, String secret) {
            if (property.isBlank()) {
                throw new GradleException("An asset entry requires a property name.");
            }
            add(assets, property, secret);
        }

        /** Adds a macro to the generated scs_credentials.h header. */
        public void nativeHeader(String macro, String secret) {
            if (!macro.matches("[A-Z][A-Z0-9_]*")) {
                throw new GradleException("Native credential macro names must match [A-Z][A-Z0-9_]*.");
            }
            add(headers, macro, secret);
        }

        private static void add(Map<String, String> entries, String name, String secret) {
            if (secret == null || !SecureCredentials.SECRET_NAME.matcher(secret).matches()) {
                throw new GradleException("Invalid secret name in the Android credentials DSL.");
            }
            String previous = entries.putIfAbsent(name, secret);
            if (previous != null && !previous.equals(secret)) {
                throw new GradleException("Conflicting Android credential declarations for " + name + ".");
            }
        }
    }
}
