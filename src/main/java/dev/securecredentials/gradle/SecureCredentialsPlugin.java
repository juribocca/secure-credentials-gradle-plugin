package dev.securecredentials.gradle;

import java.io.File;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

public final class SecureCredentialsPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        File userProperties = new File(project.getGradle().getGradleUserHomeDir(), "gradle.properties");
        boolean buildCacheRequested = project.getGradle().getStartParameter().isBuildCacheEnabled();
        project.getGradle().getSharedServices().registerIfAbsent(
                "secureCredentials", SecureCredentials.class,
                spec -> {
                    spec.getParameters().getUserPropertiesFile().fileValue(userProperties);
                    spec.getParameters().getBuildCacheRequested().set(buildCacheRequested);
                });
        project.getTasks().register("scsWhoAmI", ShowKeyIdentity.class, task -> {
            task.setGroup("help");
            task.setDescription("Shows the configured Secure Credentials Storage API key metadata.");
        });
    }
}
