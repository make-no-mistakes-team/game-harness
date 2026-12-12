package io.gameharness.survival;

import java.util.List;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.registry.MutableRegistry;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.TagGroupLoader;
import net.minecraft.resource.LifecycledResourceManagerImpl;
import net.minecraft.resource.ResourceType;
import net.minecraft.resource.VanillaDataPackProvider;

/** Bind the bundled vanilla data pack once without starting a world, server or client. */
final class VanillaTags {
    private static boolean loaded;

    static synchronized void load() {
        if (loaded) return;
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
        try (var data = new LifecycledResourceManagerImpl(ResourceType.SERVER_DATA,
                List.of(VanillaDataPackProvider.createDefaultPack()))) {
            // Fabric defers the registry freeze until game start, which these tests skip.
            for (var registry : List.of(Registries.BLOCK, Registries.FLUID, Registries.ITEM)) {
                TagGroupLoader.loadInitial(data, (MutableRegistry<?>) registry);
                registry.freeze();
            }
        }
        loaded = true;
    }
}
