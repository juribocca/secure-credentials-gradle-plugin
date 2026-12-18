package dev.securecredentials.gradle;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Properties;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.UntrackedTask;

/** Generates a properties resource for builds that explicitly package confidential values. */
@UntrackedTask(because = "Fetches live credentials and writes a resource containing them.")
public abstract class EmbedCredentials extends AbstractEmbedCredentials {
    @Internal
    public Provider<RegularFile> getPropertiesFile() {
        return getOutputDirectory().file("secure-credentials.properties");
    }

    @Override
    protected Provider<RegularFile> generatedFile() {
        return getPropertiesFile();
    }

    @Override
    protected void writeValues(OutputStream stream, Map<String, byte[]> values) throws IOException {
        Properties properties = new Properties();
        values.forEach((key, value) -> properties.setProperty(key, new String(value, StandardCharsets.UTF_8)));
        properties.store(stream, null);
    }
}
