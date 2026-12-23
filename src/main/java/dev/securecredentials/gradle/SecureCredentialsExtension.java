package dev.securecredentials.gradle;

import groovy.lang.Closure;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import javax.lang.model.SourceVersion;
import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;

/** Declares the destinations for credentials used by the build. */
public final class SecureCredentialsExtension {
    private final Project project;
    private final Android android = new Android();
    private final Archive jar = new Archive();
    private final Archive war = new Archive();
    private TaskProvider<GenerateCredentialsAccessor> accessor;
    private String accessorClass;
    private boolean androidConfigured;

    SecureCredentialsExtension(Project project) {
        this.project = project;
    }

    public void jar(Action<? super Archive> configure) {
        configureArchive("jar", "java", "scsEmbedJarCredentials", "", jar, configure);
    }

    public void jar(Closure<?> configure) {
        jar(target -> configureClosure(configure, target));
    }

    public void war(Action<? super Archive> configure) {
        configureArchive("war", "war", "scsEmbedWarCredentials", "WEB-INF/classes", war, configure);
    }

    public void war(Closure<?> configure) {
        war(target -> configureClosure(configure, target));
    }

    /** Generates an accessor in the main Java source set for the configured archive properties. */
    public void accessor(String className) {
        requirePlugin("accessor", "java");
        GenerateCredentialsAccessor.validateClassName(className);
        if (accessor != null) {
            if (!accessorClass.equals(className)) {
                throw new GradleException("Configure one secureCredentials accessor per project.");
            }
            return;
        }
        accessorClass = className;
        var directory = project.getLayout().getBuildDirectory().dir("generated/sources/secure-credentials/main");
        accessor = project.getTasks().register("scsGenerateCredentialsAccessor",
                GenerateCredentialsAccessor.class, task -> {
                    task.setGroup(SecureCredentialsPlugin.TASK_GROUP);
                    task.setDescription("Generates Java accessors for confidential archive properties.");
                    task.getClassName().set(className);
                    task.getOutputDirectory().set(directory);
                });
        updateAccessor(jar);
        updateAccessor(war);
        project.getExtensions().getByType(JavaPluginExtension.class).getSourceSets()
                .getByName(SourceSet.MAIN_SOURCE_SET_NAME).getJava().srcDir(accessor);
    }

    private void updateAccessor(Archive archive) {
        if (accessor != null) {
            var keys = List.copyOf(archive.entries.keySet());
            accessor.configure(task -> task.getKeys().addAll(keys));
        }
    }

    private void configureArchive(String archiveTask, String requiredPlugin, String generatorName,
            String archivePath, Archive archive, Action<? super Archive> configure) {
        requirePlugin(archiveTask, requiredPlugin);
        configure.execute(archive);
        if (archive.entries.isEmpty()) {
            return;
        }
        if (archive.generator == null) {
            var directory = project.getLayout().getBuildDirectory().dir("generated/secure-credentials/" + archiveTask);
            archive.generator = project.getTasks().register(generatorName, EmbedCredentials.class, task -> {
                task.setDescription("Generates confidential properties for the " + archiveTask + " archive.");
                task.getOutputDirectory().set(directory);
            });
            var properties = archive.generator.flatMap(EmbedCredentials::getPropertiesFile);
            var credentials = project.copySpec(spec -> spec.from(properties).into(archivePath));
            project.getTasks().named(archiveTask, Jar.class).configure(task -> task.with(credentials));
        }
        archive.generator.configure(task -> task.getEntries().set(archive.entries));
        updateAccessor(archive);
    }

    private void requirePlugin(String block, String plugin) {
        if (!project.getPluginManager().hasPlugin(plugin)) {
            throw new GradleException("secureCredentials." + block + " requires the Gradle '" + plugin + "' plugin.");
        }
    }

    public static final class Archive {
        private final Map<String, String> entries = new LinkedHashMap<>();
        private TaskProvider<EmbedCredentials> generator;

        public void property(String name, String secret) {
            addProperty(entries, name, secret, "archive property");
        }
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
        private String accessorClass;

        /** Generates a Java accessor for Android asset properties. */
        public void accessor(String className) {
            GenerateCredentialsAccessor.validateClassName(className);
            if (accessorClass != null && !accessorClass.equals(className)) {
                throw new GradleException("Configure one secureCredentials Android accessor per module.");
            }
            accessorClass = className;
        }

        String accessorClass() {
            return accessorClass;
        }

        Set<String> assetKeys() {
            Set<String> keys = new LinkedHashSet<>();
            for (Rule rule : rules) {
                keys.addAll(rule.entries().assets.keySet());
            }
            return keys;
        }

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
            addProperty(assets, property, secret, "Android asset property");
        }

        /** Adds a macro to the generated scs_credentials.h header. */
        public void nativeHeader(String macro, String secret) {
            if (!macro.matches("[A-Z][A-Z0-9_]*")) {
                throw new GradleException("Native credential macro names must match [A-Z][A-Z0-9_]*.");
            }
            add(headers, macro, secret);
        }
    }

    private static void addProperty(Map<String, String> entries, String name, String secret, String destination) {
        if (name == null || name.isBlank()) {
            throw new GradleException("A " + destination + " requires a property name.");
        }
        add(entries, name, secret);
    }

    private static void add(Map<String, String> entries, String name, String secret) {
        if (secret == null || !SecureCredentials.SECRET_NAME.matcher(secret).matches()) {
            throw new GradleException("Invalid secret name in the credentials DSL.");
        }
        String previous = entries.putIfAbsent(name, secret);
        if (previous != null && !previous.equals(secret)) {
            throw new GradleException("Conflicting credential declarations for " + name + ".");
        }
    }
}
