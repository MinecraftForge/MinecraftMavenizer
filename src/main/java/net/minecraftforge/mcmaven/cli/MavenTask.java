/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.cli;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import org.jetbrains.annotations.Nullable;

import joptsimple.OptionParser;
import joptsimple.OptionSet;
import joptsimple.OptionSpec;
import joptsimple.OptionSpecBuilder;
import net.minecraftforge.mcmaven.impl.Mavenizer;
import net.minecraftforge.mcmaven.impl.MinecraftMaven;
import net.minecraftforge.mcmaven.impl.cache.Cache;
import net.minecraftforge.mcmaven.impl.mappings.Mappings;
import net.minecraftforge.mcmaven.impl.util.Artifact;
import net.minecraftforge.mcmaven.impl.util.Constants;

import static net.minecraftforge.mcmaven.impl.Mavenizer.LOGGER;

class MavenTask {
    static OptionParser run(String[] args, boolean getParser) throws Exception {
        var parser = new OptionParser();
        parser.allowsUnrecognizedOptions();

        //@formatter:off
        // help message
        var helpO = parser.accepts("help",
            "Displays this help message and exits")
            .forHelp();

        // root cache directory
        var cacheO = parser.accepts("cache",
            "Directory to store data needed for this program")
            .withRequiredArg().ofType(File.class).defaultsTo(new File("cache"));

        // per-project cache directory, This is where all the post processed files are cached
        var localCacheO = parser.accepts("local-cache",
            "Directory to store the project specific cache files, opposed to the global cache")
            .withRequiredArg().ofType(File.class).defaultsTo(new File("cache/local"));

        // jdk cache directory
        var jdkCacheO = parser.accepts("jdk-cache",
            "Directory to store jdks downloaded from the disco api")
            .withRequiredArg().ofType(File.class).defaultsTo(new File("cache/jdks"));

        // artifact version (NOT "display the program version")
        var versionO = parser.accepts("version",
            "The specific artifact version to generate")//, if none is specified, will attempt the 'latest' and 'recommended' for each Minecraft version")
            .withOptionalArg().ofType(String.class);

        // artifact to generate
        var artifactO = parser.accepts("artifact",
            "The artifact to attempt to generate, see the code for supported formats")
            .withRequiredArg().ofType(String.class).defaultsTo(Constants.FORGE_ARTIFACT);

        // root output directory
        var outputO = parser.accepts("output",
            "Root directory to generate the maven repository")
            .withRequiredArg().ofType(File.class).defaultsTo(new File("output"));

        // dependencies only
        var dependenciesOnlyO = parser.accepts("dependencies-only",
            "Outputs the maven containing only the Gradle Module and POM for the artifact's dependencies without outputting the artifact itself");

        // offline mode, fail on downloads
        var offlineO = parser.accepts("offline",
            "Do not attempt to download anything (allows offline operations, if possible)")
            .forHelp();

        // cache only, fail if out-of-date
        var cacheOnlyO = parser.accepts("cache-only",
            "Only use caches, fail if any downloads need to occur or if a task needs to do work");

        // ignore caches, currently only invalidates HashStore entries
        var ignoreCacheO = parser.accepts("ignore-cache",
            "Forces all cache checks to fail, which results in all tasks re-running")
            .availableUnless(cacheOnlyO);
        cacheOnlyO.availableUnless(ignoreCacheO);

        // Add extra memory to the java decompile and recompile tasks
        var decompileMemoryO = parser.accepts("decompile-memory",
            "Overrides the -Xmx argument passed into the decompile sub-processes")
            .withRequiredArg();

        var mappingsO = parser.accepts("mappings",
            "Mappings to use for this artifact. Formatted as channel:version")
            .withRequiredArg().ofType(String.class);

        var parchmentO = parser.accepts("parchment",
            "Version of parchment mappings to use, snapshots are not supported")
            .availableUnless(mappingsO)
            .withRequiredArg();

        var foreignRepositoryO = parser.accepts("repository",
            "EXPERIMENTAL: URL of a foreign maven repository to use for dependencies. The format is \"name,url\". The name must not include any commas.")
            .withRequiredArg().ofType(String.class);

        var globalAuxiliaryVariantsO = parser.accepts("global-auxiliary-variants",
            "Declares sources and javadoc jars as global variants, no matter the mapping version. This is used to work around gradle/gradle#35065");

        var disableGradleO = parser.accepts("disable-gradle",
            "Disables the gradle module file, and writes all mappings to the main artifact files.");

        var stubO = parser.accepts("stub",
            "Runs any generated jar through a stub tool, deleting data files and stubbing all class files. The resulting jar can be compiled against but is non-functional.");

        var accessTransformerO = parser.accepts("access-transformer",
            "An AccessTransformer config to apply to the artifacts that have been built. This is a work around for Gradle's broken ArtifactTransformer system. https://github.com/MinecraftForge/ForgeGradle/issues/1023")
            .withRequiredArg().ofType(File.class);

        var facadeConfigO = parser.accepts("facade-config",
            "A Facade Config, which allows injecting interfaces to the built artifacts.")
            .withRequiredArg().ofType(File.class);

        var outputJsonO = parser.accepts("output-json",
            "File to write extended output data to. Not compatible with bulk operations.")
            .withRequiredArg().ofType(File.class);

        var shorthandOptions = new HashMap<String, OptionSpecBuilder>();
        var artifacts = Map.of(
            "forge",  Constants.FORGE_ARTIFACT,
            "fml",    Constants.FMLONLY_ARTIFACT,
            "mc",     "net.minecraft:joined",
            "joined", "net.minecraft:joined",
            "client", "net.minecraft:client",
            "server", "net.minecraft:server",
            "mapping-data", "net.minecraft:mappings"
        );
        for (var entry : artifacts.entrySet()) {
            var key = entry.getKey();
            var option = parser.accepts(entry.getKey(),
                "Shorthand for --artifact " + entry.getValue());
            shorthandOptions.put(key, option);

            // do not allow with --artifact
            option.availableUnless(artifactO);
        }
        shorthandOptions.forEach((key, option) -> {
            // do not allow with other keys in the artifacts map
            for (var other : shorthandOptions.keySet()) {
                if (!other.equals(key))
                    option.availableUnless(other);
            }
        });
        //@formatter:on

        if (getParser)
            return parser;

        var options = parser.parse(args);
        if (options.has(helpO)) {
            parser.printHelpOn(LOGGER.getInfo());
            LOGGER.release();
            return parser;
        }

        // global options
        if (options.has(offlineO))
            Mavenizer.setOffline();
        if (options.has(cacheOnlyO))
            Mavenizer.setCacheOnly();
        if (options.has(ignoreCacheO))
            Mavenizer.setIgnoreCache();
        if (options.has(decompileMemoryO))
            Mavenizer.setDecompileMemory(options.valueOf(decompileMemoryO));

        var output = options.valueOf(outputO);
        var cache = options.valueOf(cacheO);
        var jdkCache = !options.has(cacheO) || options.has(jdkCacheO)
            ? options.valueOf(jdkCacheO)
            : new File(cache, "jdks");
        var localCache = !options.has(cacheO) || options.has(localCacheO)
            ? options.valueOf(localCacheO)
            : new File(cache, "local");

        Artifact artifact = null;
        for (var entry : artifacts.entrySet()) {
            if (options.has(entry.getKey())) {
                artifact = Artifact.from(entry.getValue());
                break;
            }
        }

        if (artifact == null)
            artifact = Artifact.from(options.valueOf(artifactO));

        if (artifact.getVersion() == null)
            artifact = artifact.withVersion(options.valueOf(versionO));

        var mappings = getMappings(options, mappingsO, parchmentO);

        var foreignRepositories = new HashMap<String, String>();
        for (var s : options.valuesOf(foreignRepositoryO)) {
            var split = s.split(",", 2);
            foreignRepositories.put(split[0], split[1]);
        }

        var mcmaven = new MinecraftMaven(
            output,
            options.has(dependenciesOnlyO),
            new Cache(cache, localCache, jdkCache, foreignRepositories),
            mappings,
            foreignRepositories,
            options.has(globalAuxiliaryVariantsO),
            options.has(disableGradleO),
            options.has(stubO),
            new ArrayList<>(options.valuesOf(accessTransformerO)),
            new ArrayList<>(options.valuesOf(facadeConfigO)),
            options.valueOf(outputJsonO)
        );
        mcmaven.run(artifact);

        return parser;
    }

    private static @Nullable Mappings getMappings(OptionSet options, OptionSpec<String> mappingsO, OptionSpec<String> parchmentO) {
        if (options.has(parchmentO))
            return Mappings.of("parchment", options.valueOf(parchmentO));
        if (options.has(mappingsO))
            return Mappings.of(options.valueOf(mappingsO));
        return null;
    }
}
