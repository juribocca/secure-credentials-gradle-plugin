package dev.securecredentials.gradle;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.UntrackedTask;

/** Generates a C or C++ header containing string literals for selected values. */
@UntrackedTask(because = "Fetches live credentials and writes a native header containing them.")
public abstract class EmbedNativeCredentials extends AbstractEmbedCredentials {
    private static final Pattern MACRO_NAME = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final HexFormat BYTE_ESCAPES = HexFormat.of().withPrefix("\\x");

    @Internal
    public Provider<RegularFile> getHeaderFile() {
        return getOutputDirectory().file("scs_credentials.h");
    }

    @Override
    protected Provider<RegularFile> generatedFile() {
        return getHeaderFile();
    }

    @Override
    protected void writeValues(OutputStream stream, Map<String, byte[]> values) throws IOException {
        Writer writer = new OutputStreamWriter(stream, StandardCharsets.US_ASCII);
        writer.write("#pragma once\n");
        for (Map.Entry<String, byte[]> entry : values.entrySet()) {
            if (!MACRO_NAME.matcher(entry.getKey()).matches()) {
                throw new GradleException("Native credential macro names must match [A-Z][A-Z0-9_]*.");
            }
            writer.write("#define " + entry.getKey() + " \"");
            writer.write(BYTE_ESCAPES.formatHex(entry.getValue()));
            writer.write("\"\n");
        }
        writer.flush();
    }
}
