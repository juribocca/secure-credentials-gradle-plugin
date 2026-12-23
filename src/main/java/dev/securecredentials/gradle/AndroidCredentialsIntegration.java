package dev.securecredentials.gradle;

import groovy.json.JsonOutput;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import kotlin.jvm.functions.Function1;
import org.codehaus.groovy.runtime.InvokerHelper;
import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskProvider;

/** Loaded only in an Android module so ordinary Gradle consumers need no AGP dependency. */
final class AndroidCredentialsIntegration {
    private AndroidCredentialsIntegration() {}

    static void configure(Project project, SecureCredentialsExtension.Android rules) {
        Object components = project.getExtensions().getByName("androidComponents");
        // AGP may be loaded by a child project, below this plugin's classloader.
        call(components, "finalizeDsl", (Action<Object>) android -> {
            Object features = property(android, "buildFeatures");
            if (rules.has(entries -> !entries.fields.isEmpty())) {
                call(features, "setBuildConfig", true);
            }
            if (rules.has(entries -> !entries.strings.isEmpty())) {
                call(features, "setResValues", true);
            }
            if (rules.has(entries -> !entries.headers.isEmpty())
                    && property(property(property(android, "externalNativeBuild"), "cmake"), "path") == null) {
                throw new GradleException("Android native credential headers require an external CMake build.");
            }
        });
        Object selector = call(call(components, "selector"), "all");
        call(components, "onVariants", selector, (Action<Object>) variant -> configureVariant(project, rules, variant));
    }

    private static void configureVariant(
            Project project, SecureCredentialsExtension.Android rules, Object variant) {
        Map<String, String> flavors = new LinkedHashMap<>();
        for (Object flavor : (Iterable<?>) property(variant, "productFlavors")) {
            flavors.put((String) property(flavor, "first"), (String) property(flavor, "second"));
        }
        String name = (String) property(variant, "name");
        String suffix = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        String buildType = (String) property(variant, "buildType");
        SecureCredentialsExtension.Destinations entries = rules.forVariant(name, buildType, flavors);
        if (rules.accessorClass() != null) {
            configureAccessor(project, rules, variant, name, suffix);
        }
        if (!entries.fields.isEmpty() || !entries.strings.isEmpty()) {
            configureValues(project, variant, name, suffix, entries);
        }
        if (!entries.assets.isEmpty()) {
            TaskProvider<EmbedCredentials> assets = project.getTasks().register(
                    "scsEmbed" + suffix + "Assets", EmbedCredentials.class, task -> {
                        task.getEntries().set(entries.assets);
                        task.setDescription("Generates the confidential properties asset for " + name + ".");
                    });
            Object sources = property(property(variant, "sources"), "assets");
            if (sources == null) {
                throw new GradleException("The Android variant does not support generated assets.");
            }
            Function1<EmbedCredentials, DirectoryProperty> outputDirectory = EmbedCredentials::getOutputDirectory;
            call(sources, "addGeneratedSourceDirectory", assets, outputDirectory);
        }
        if (!entries.headers.isEmpty()) {
            configureHeader(project, variant, name, suffix, entries.headers);
        }
    }

    private static void configureAccessor(Project project, SecureCredentialsExtension.Android rules,
            Object variant, String name, String suffix) {
        var directory = project.getLayout().getBuildDirectory()
                .dir("generated/sources/secure-credentials/" + name);
        var keys = rules.assetKeys();
        String className = rules.accessorClass();
        var generator = project.getTasks().register("scsGenerate" + suffix + "CredentialsAccessor",
                GenerateCredentialsAccessor.class, task -> {
                    task.setGroup(SecureCredentialsPlugin.TASK_GROUP);
                    task.setDescription("Generates a Java accessor for confidential assets in " + name + ".");
                    task.getClassName().set(className);
                    task.getKeys().set(keys);
                    task.getAndroidAssets().set(true);
                    task.getOutputDirectory().set(directory);
                });
        Object java = property(property(variant, "sources"), "java");
        if (java == null) {
            throw new GradleException("The Android variant does not support generated Java sources.");
        }
        Function1<GenerateCredentialsAccessor, DirectoryProperty> outputDirectory =
                GenerateCredentialsAccessor::getOutputDirectory;
        call(java, "addGeneratedSourceDirectory", generator, outputDirectory);
    }

    @SuppressWarnings("unchecked")
    private static void configureValues(Project project, Object variant, String name, String suffix,
            SecureCredentialsExtension.Destinations entries) {
        Map<String, String> values = new LinkedHashMap<>();
        entries.fields.forEach((key, secret) -> values.put("buildConfig." + key, secret));
        entries.strings.forEach((key, secret) -> values.put("resource." + key, secret));
        TaskProvider<EmbedCredentials> generator = project.getTasks().register(
                "scsEmbed" + suffix + "Values", EmbedCredentials.class, task -> {
                    task.getEntries().set(values);
                    task.setDescription("Generates confidential Android values for " + name + ".");
                    task.getOutputDirectory().set(project.getLayout().getBuildDirectory()
                            .dir("generated/secure-credentials/" + name + "/values"));
                });
        project.getTasks().configureEach(task -> {
            if ((!entries.fields.isEmpty() && task.getName().equals("generate" + suffix + "BuildConfig"))
                    || (!entries.strings.isEmpty() && task.getName().equals("generate" + suffix + "ResValues"))) {
                task.dependsOn(generator);
            }
        });
        Provider<RegularFile> generated = generator.flatMap(EmbedCredentials::getPropertiesFile);
        Provider<Properties> properties = project.getProviders().fileContents(generated)
                .getAsText().map(AndroidCredentialsIntegration::readProperties);
        if (!entries.fields.isEmpty()) {
            var fields = (MapProperty<String, Object>) property(variant, "buildConfigFields");
            Class<?> fieldType = androidType(variant, "BuildConfigField");
            entries.fields.keySet().forEach(key -> fields.put(key, properties.map(result ->
                    InvokerHelper.invokeConstructorOf(fieldType,
                            new Object[] {"String", JsonOutput.toJson(result.getProperty("buildConfig." + key)), null}))));
        }
        if (!entries.strings.isEmpty()) {
            var strings = (MapProperty<Object, Object>) property(variant, "resValues");
            Class<?> resourceType = androidType(variant, "ResValue");
            entries.strings.keySet().forEach(key -> strings.put(call(variant, "makeResValueKey", "string", key),
                    properties.map(result -> InvokerHelper.invokeConstructorOf(resourceType,
                            new Object[] {androidString(result.getProperty("resource." + key)), null}))));
        }
    }

    @SuppressWarnings("unchecked")
    private static void configureHeader(Project project, Object variant, String name, String suffix,
            Map<String, String> entries) {
        var includeDirectory = project.getLayout().getBuildDirectory()
                .dir("generated/secure-credentials/" + name + "/native");
        Object nativeBuild = property(variant, "externalNativeBuild");
        if (nativeBuild == null) {
            throw new GradleException("The Android variant does not have an external native build.");
        }
        var arguments = (ListProperty<String>) property(nativeBuild, "arguments");
        arguments.add(includeDirectory.map(directory ->
                "-DSCS_GENERATED_INCLUDE_DIR=" + directory.getAsFile().getAbsolutePath().replace(File.separator, "/")));
        TaskProvider<EmbedNativeCredentials> generator = project.getTasks().register(
                "scsEmbed" + suffix + "NativeHeader", EmbedNativeCredentials.class, task -> {
                    task.getEntries().set(entries);
                    task.getOutputDirectory().set(includeDirectory);
                    task.setDescription("Generates the confidential C/C++ header for " + name + ".");
                });
        Provider<RegularFile> header = generator.flatMap(EmbedNativeCredentials::getHeaderFile);
        project.afterEvaluate(ignored -> project.getTasks().configureEach(task -> {
            // AGP can name the working task after the build type, including for flavored variants.
            if (task.getName().startsWith("buildCMake") && name.equals(property(task, "variantName"))) {
                task.dependsOn(generator);
                task.getInputs().file(header).withPathSensitivity(PathSensitivity.NONE);
            }
        }));
    }

    private static Class<?> androidType(Object variant, String name) {
        try {
            return variant.getClass().getClassLoader().loadClass("com.android.build.api.variant." + name);
        } catch (ClassNotFoundException error) {
            throw new GradleException("The installed Android Gradle Plugin does not expose " + name + ".", error);
        }
    }

    private static Object property(Object instance, String name) {
        return InvokerHelper.getProperty(instance, name);
    }

    private static Object call(Object instance, String name, Object... arguments) {
        return InvokerHelper.invokeMethod(instance, name, arguments);
    }

    private static Properties readProperties(String text) {
        Properties properties = new Properties();
        try {
            properties.load(new StringReader(text));
            return properties;
        } catch (IOException | IllegalArgumentException error) {
            throw new GradleException("Could not read generated Android credentials.");
        }
    }

    private static String androidString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\u000d") + "\"";
    }
}
