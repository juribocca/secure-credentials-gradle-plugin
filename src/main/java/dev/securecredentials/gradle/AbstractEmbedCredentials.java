package dev.securecredentials.gradle;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.configuration.BuildFeatures;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.services.ServiceReference;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;

public abstract class AbstractEmbedCredentials extends DefaultTask {
    protected AbstractEmbedCredentials() {
        setGroup(SecureCredentialsPlugin.TASK_GROUP);
    }

    @ServiceReference("secureCredentials")
    public abstract Property<SecureCredentials> getCredentials();

    /** Maps names in the generated file to names in the credentials API. */
    @Input
    public abstract MapProperty<String, String> getEntries();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    protected abstract Provider<RegularFile> generatedFile();

    protected abstract void writeValues(OutputStream stream, Map<String, byte[]> values) throws IOException;

    @Inject
    protected abstract BuildFeatures getBuildFeatures();

    @TaskAction
    public final void embed() throws IOException {
        getLogger().warn(
                "WARNING [{}]: Packaging keeps these confidential values out of source control when generated "
                        + "files are excluded. Anyone with access to the artifact can extract them. "
                        + "Without --no-build-cache --no-configuration-cache, confidential values supplied by the plugin "
                        + "may remain in Gradle caches if caching is enabled.",
                getPath());
        if (getBuildFeatures().getConfigurationCache().getActive().get()) {
            throw new GradleException("Embedding credentials requires --no-configuration-cache --no-build-cache.");
        }
        SecureCredentials credentials = getCredentials().get();
        credentials.requireBuildCacheDisabledForEmbedding();
        Map<String, String> entries = getEntries().get();
        if (entries.isEmpty() || entries.containsKey("")) {
            throw new GradleException("Configure at least one entry with a nonempty key.");
        }

        Map<String, byte[]> values = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                values.put(entry.getKey(), credentials.read(entry.getValue()));
            }

            Path directory = Files.createDirectories(getOutputDirectory().get().getAsFile().toPath());
            Path temporary = Files.createTempFile(directory, "credentials-", ".tmp");
            try {
                try (OutputStream stream = Files.newOutputStream(temporary)) {
                    writeValues(stream, values);
                }
                Files.move(temporary, generatedFile().get().getAsFile().toPath(), StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } finally {
            values.values().forEach(value -> Arrays.fill(value, (byte) 0));
        }
    }
}
