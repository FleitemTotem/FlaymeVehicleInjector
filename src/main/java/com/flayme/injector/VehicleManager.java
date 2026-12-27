package com.flayme.injector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class VehicleManager {

    private static final List<Path> VEHICLES = new ArrayList<>();

    private VehicleManager() {}

    public static void initialize() throws IOException {
        VEHICLES.clear();

        Path directory = FlaymeVehicleInjector.VEHICLES_DIR;

        Files.createDirectories(directory);

        try (var folders = Files.list(directory)) {
            folders.filter(Files::isDirectory)
                    .forEach(VEHICLES::add);
        }

        FlaymeVehicleInjector.LOGGER.info(
                "Discovered {} vehicle packages",
                VEHICLES.size()
        );
    }

    public static List<Path> getVehicles() {
        return List.copyOf(VEHICLES);
    }
}
