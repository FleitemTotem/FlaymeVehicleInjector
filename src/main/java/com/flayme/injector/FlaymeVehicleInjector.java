package com.flayme.injector;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class FlaymeVehicleInjector implements ModInitializer {

    public static final String MOD_ID = "flayme_vehicle_injector";
    public static final Logger LOGGER =
            LoggerFactory.getLogger(MOD_ID);

    public static final Path VEHICLES_DIR =
            FabricLoader.getInstance()
                    .getConfigDir()
                    .resolve("flayme_vehicles");

    @Override
    public void onInitialize() {
        LOGGER.info("================================");
        LOGGER.info(" Flayme Vehicle Injector");
        LOGGER.info(" Initializing...");
        LOGGER.info("================================");

        try {
            Files.createDirectories(VEHICLES_DIR);

            VehicleManager.initialize();

            LOGGER.info("Vehicle directory: {}", VEHICLES_DIR);
            LOGGER.info("Injector initialized successfully!");

        } catch (IOException exception) {
            LOGGER.error("Failed to initialize vehicle system", exception);
        }
    }
}
