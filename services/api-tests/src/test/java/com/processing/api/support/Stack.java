package com.processing.api.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class Stack {
    private Stack() {
    }

    public static void compose(String... arguments) {
        Path project = Path.of(System.getProperty("basedir")).getParent().getParent();
        List<String> command = new ArrayList<>(List.of("docker", "compose", "-f", "services/api-tests/compose.yaml"));
        command.addAll(List.of(arguments));
        Path log = Path.of("target", "stack-control.log");
        try {
            Files.createDirectories(log.getParent());
            Process process = new ProcessBuilder(command).directory(project.toFile())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("Docker Compose не завершился за 90 секунд: " + command);
            }
            if (process.exitValue() != 0) {
                throw new AssertionError("Docker Compose: " + command + "\n" + Files.readString(log));
            }
        } catch (IOException exception) {
            throw new IllegalStateException("Не удалось запустить Docker Compose", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание Docker Compose прервано", exception);
        }
    }
}
