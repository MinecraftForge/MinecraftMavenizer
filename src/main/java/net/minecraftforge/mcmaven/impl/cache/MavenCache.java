/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */
package net.minecraftforge.mcmaven.impl.cache;

import net.minecraftforge.mcmaven.impl.Mavenizer;
import net.minecraftforge.mcmaven.impl.util.Artifact;
import net.minecraftforge.mcmaven.impl.util.ComparableVersion;
import net.minecraftforge.mcmaven.impl.util.StupidHacks;
import net.minecraftforge.util.download.DownloadUtils;
import net.minecraftforge.util.hash.HashFunction;
import net.minecraftforge.mcmaven.impl.util.Util;
import net.minecraftforge.util.hash.HashUtils;
import org.jetbrains.annotations.ApiStatus;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static net.minecraftforge.mcmaven.impl.Mavenizer.LOGGER;

// TODO: [MCMavenizer][MavenCache] Handle download failures properly
/** Represents the maven cache for this tool. */
public sealed class MavenCache permits MinecraftMavenCache {
    private static final HashFunction[] DEFAULT_HASHES = {
        // can't use SHA256/512 as gradle doesn't always update those files. Depending on version used to publish
        //HashFunction.SHA256,
        HashFunction.sha1()
        //HashFunction.MD5
    };

    private final HashFunction[] knownHashes;
    private final File cache;
    private final String repo;
    private final List<MavenCache> foreignRepositories;
    private final boolean isFileRepo;

    /**
     * Initializes a new maven cache with the given name, repository, and cache directory.
     *
     * @param name The name
     * @param repo The repo
     * @param root The cache directory
     */
    public MavenCache(String name, String repo, File root) {
        this(name, repo, root, DEFAULT_HASHES);
    }

    @ApiStatus.Experimental
    public MavenCache(String name, String repo, File root, Map<String, String> foreignRepositories) {
        this(name, repo, root, foreignRepositories, DEFAULT_HASHES);
    }

    public MavenCache(String name, String repo, File root, HashFunction... knownHashes) {
        this(name, repo, root, Map.of(), knownHashes);
    }

    public MavenCache(String name, String repo, File root, Map<String, String> foreignRepositories, HashFunction... knownHashes) {
        this.cache = new File(root, "maven/" + name);
        this.repo = repo;
        this.foreignRepositories = new ArrayList<>(foreignRepositories.size());
        for (var entry : foreignRepositories.entrySet()) {
            var n = entry.getKey();
            var r = entry.getValue();
            this.foreignRepositories.add(new MavenCache(n, r, root));
        }
        this.knownHashes = knownHashes;
        this.isFileRepo = this.repo.startsWith("file:");
    }

    public final File getFolder() {
        return this.cache;
    }

    /**
     * Downloads a maven artifact.
     *
     * @param artifact The artifact
     * @return The downloaded artifact
     *
     * @throws IOException If an error occurs while downloading the file
     */
    @SuppressWarnings("JavadocDeclaration") // IOException thrown by Util.sneak
    public final File download(Artifact artifact) {
        try {
            if (artifact.getVersion() == null)
                throw new IllegalArgumentException("Can not download artifact with null version: " + artifact);

            var resolved = resolve(artifact);
            return download(false, resolved.getPath());
        } catch (Exception e) {
            if (!this.foreignRepositories.isEmpty()) {
                for (var repo : this.foreignRepositories) {
                    try {
                        return repo.download(artifact);
                    } catch (Exception s) {
                        e.addSuppressed(s);
                    }
                }
            }

            return Util.sneak(e);
        }
    }

    /**
     * Downloads the maven metadata for an artifact.
     *
     * @param artifact The artifact
     * @return The downloaded maven metadata
     *
     * @throws IOException If an error occurs while downloading the file
     * @see #downloadVersionMeta(Artifact)
     */
    @SuppressWarnings("JavadocDeclaration") // IOException thrown by Util.sneak
    public final File downloadMeta(Artifact artifact) {
        try {
            return download(true, artifact.getGroup().replace('.', '/') + '/' + artifact.getName() + "/maven-metadata.xml");
        } catch (Exception e) {
            if (!this.foreignRepositories.isEmpty()) {
                for (var repo : this.foreignRepositories) {
                    try {
                        return repo.downloadMeta(artifact);
                    } catch (Exception s) {
                        e.addSuppressed(s);
                    }
                }
            }

            return Util.sneak(e);
        }
    }

    /**
     * Downloads the maven metadata for an artifact and its version.
     *
     * @param artifact The artifact
     * @return The downloaded maven metadata
     *
     * @throws IOException If an error occurs while downloading the file
     */
    @SuppressWarnings("JavadocDeclaration") // IOException thrown by Util.sneak
    public final File downloadVersionMeta(Artifact artifact) {
        try {
            return download(true, artifact.getFolder() + "/maven-metadata.xml");
        } catch (Exception e) {
            if (!this.foreignRepositories.isEmpty()) {
                for (var repo : this.foreignRepositories) {
                    try {
                        return repo.downloadVersionMeta(artifact);
                    } catch (Exception s) {
                        e.addSuppressed(s);
                    }
                }
            }

            return Util.sneak(e);
        }
    }

    /**
     * Downloads a maven file.
     *
     * @param changing If we should ignore the cache
     * @param path     The path of the file to download
     * @return The downloaded file
     *
     * @throws IOException If an error occurs while downloading the file
     */
    protected File download(boolean changing, String path) throws IOException {
        var target = new File(cache, path);

        // if we're a local file, let short circuit and just return that file
        if (this.isFileRepo) {
            try {
                var uri = new URI(this.repo + path);
                var file = new File(uri.getPath());
                if (file.exists()) {
                    LOGGER.debug("Using Local " + file.getAbsolutePath());
                    return file;
                }
            } catch (URISyntaxException e) {
                throw new IOException(e);
            }
        }


        if (target.exists()) {
            boolean invalidHash = false;

            // TODO [MCMavenizer][Cache] Double check hashes of existing files
            // maybe set it so we only do this for files from forge maven?
            /* check if existing files don't match the hash for the file, this would happen if something corrupted the file
             * But honestly just a waste of time.
            var existingTypes = new ArrayList<HashFunction>();
            var existing = new ArrayList<String>();
            for (var func : known_hashes) {
                var hfile = new File(target.getAbsolutePath() + '.' + func.extension());
                if (hfile.exists()) {
                    try {
                        existingTypes.add(func);
                        existing.add(Files.readAllLines(hfile.toPath()).get(0));
                    } catch (IOException e) {
                        throw new RuntimeException("Could not download " + repo + path + ", Error reading cached file", e);
                    }
                }
            }

            try {
                var computed = Util.bulkHash(target, existingTypes.toArray(HashFunction[]::new));
                for (int x = 0; x < computed.length; x++) {
                    var fhash = existing.get(x);
                    var chash = computed[x];
                    if (!fhash.equals(chash)) {
                        log("Corrupt file on disc: " + target.getAbsolutePath());
                        log("Expected: " + fhash);
                        log("Actual:   " + chash);
                        invalidHash = true;
                        break;
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException("Failed to read " + target.getAbsolutePath(), e);
            }
             */

            if (!invalidHash && changing) {
                for (var func : knownHashes) {
                    if (Mavenizer.isOffline()) continue;

                    LOGGER.debug("Downloading " + repo + path + '.' + func.extension());
                    var rhash = DownloadUtils.tryDownloadString(repo + path + '.' + func.extension());
                    if (rhash == null)
                        continue;

                    try {
                        var chash = func.hash(target);
                        if (!rhash.startsWith(chash)) {
                            LOGGER.error("Outdated cached file: " + target.getAbsolutePath());
                            LOGGER.error("Expected: " + rhash);
                            LOGGER.error("Actual:   " + chash);
                            invalidHash = true;
                        }
                    } catch (IOException e) {
                        throw new RuntimeException("Could not download " + repo + path + ", Error reading cached file", e);
                    }

                    // Only care about the first hash the server returns, be it valid or not
                    break;
                }
            }

            if (!invalidHash)
                return target;

            Mavenizer.assertNotCacheOnly();
            target.delete();
        }

        Mavenizer.assertNotCacheOnly();
        Mavenizer.assertOnline();
        downloadFile(target, path);
        HashUtils.updateHash(target, knownHashes);
        return target;
    }

    /**
     * Downloads a maven file.
     *
     * @param target The file to download to
     * @param path   The path of the file to download
     * @throws IOException If an error occurs while downloading the file
     */
    protected void downloadFile(File target, String path) throws IOException {
        // TODO Currently there is no handling if the download fails. For now, I'm throwing the exception.
        LOGGER.debug("Downloading " + this.repo + path);
        DownloadUtils.downloadFile(target, this.repo + path);
    }

    /**
     * @param artifact The artifact
     * @return A lazy view of the available versions of the artifact
     */
    public Versions getVersions(Artifact artifact) {
        return new Versions(artifact);
    }

    /**
     * A lazy view of the versions of a maven artifact, as returned by {@link #getVersions(Artifact)}.
     * <p>
     * {@link #entries()} resolves the live version list from the repository through the cache on
     * first use, dropping the cached list so both are never held at once. {@link #has(String)}
     * checks the cached {@code maven-metadata.xml} on disk first, so a version that is already
     * listed in the cache resolves with zero network calls, falling back to the live list only
     * when the version is absent from the cache.
     * <p>
     * Versions rejected by {@link StupidHacks#filterVersionList(Artifact, List)} (eg: 1.12.2)
     * are removed from the list entirely, so both {@link #entries()} and {@link #has(String)}
     * treat them as absent.
     */
    public final class Versions {
        private final Artifact artifact;
        private List<String> live;
        private List<String> cached;

        private Versions(Artifact artifact) {
            this.artifact = artifact;
        }

        /**
         * @return The live version list of the artifact, resolved on first use
         */
        public List<String> entries() {
            if (this.live == null) {
                this.live = parseMetadata(this.artifact, downloadMeta(this.artifact));
                // The live list fully supersedes the cached one, drop it to save memory
                this.cached = null;
            }
            return this.live;
        }

        /**
         * @param version The version to check
         * @return True if the version exists for the artifact
         */
        public boolean has(String version) {
            if (this.live != null)
                return this.live.contains(version);

            if (this.cached == null) {
                var meta = new File(MavenCache.this.cache, this.artifact.getGroup().replace('.', '/') + '/' + this.artifact.getName() + "/maven-metadata.xml");
                this.cached = meta.exists() ? parseMetadata(this.artifact, meta) : List.of();
            }

            if (this.cached.contains(version)) {
                LOGGER.debug("Version " + version + " found in cached metadata for " + this.artifact.getGroup() + ':' + this.artifact.getName() + ", no network needed");
                return true;
            }

            return this.entries().contains(version);
        }
    }

    /**
     * Parses the list of versions from a maven-metadata.xml file.
     *
     * @param artifact The artifact the metadata belongs to
     * @param meta     The maven-metadata.xml file
     * @return The versions listed in the file, in document order, minus any filtered by {@link StupidHacks#filterVersionList(Artifact, List)}
     */
    private static List<String> parseMetadata(Artifact artifact, File meta) {
        try (InputStream input = new FileInputStream(meta)) {
            Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(input);
            NodeList lst = doc.getElementsByTagName("version");
            List<String> ret = new ArrayList<>();
            for (int x = 0; x < lst.getLength(); x++)
                ret.add(lst.item(x).getTextContent());
            StupidHacks.filterVersionList(artifact, ret);
            return ret;
        } catch (SAXException | IOException | ParserConfigurationException e) {
            throw new RuntimeException("Failed to parse " + meta.getAbsolutePath(), e);
        }
    }

    /**
     * Try and resolve dynamic versions.
     */
    private Artifact resolve(Artifact artifact) {
        var version = artifact.getVersion();
        if (version == null)
            throw new IllegalArgumentException("Can not resolve null version: " + artifact);

        if (version.endsWith("+")) {
            var versions = getVersions(artifact).entries();

            if (version.length() > 1) {
                var prefix = version.substring(0, version.length() - 1);
                for (var itr = versions.iterator(); itr.hasNext(); ) {
                    var v = itr.next();
                    if (!v.startsWith(prefix))
                        itr.remove();
                }
            }

            ComparableVersion ret = null;
            for (var ver : versions) {
                ComparableVersion comp = null;
                try {
                    comp = new ComparableVersion(ver);
                } catch (Exception e) {
                    LOGGER.debug("Failed to parse version " + ver + " while resolving " + artifact + ", skipping");
                    continue;
                }

                // Grab the highest version
                if (ret == null || ret.compareTo(comp) < 0)
                    ret = comp;
            }

            if (ret != null)
                artifact = artifact.withVersion(ret.toString());
        }

        return artifact;
    }
}
