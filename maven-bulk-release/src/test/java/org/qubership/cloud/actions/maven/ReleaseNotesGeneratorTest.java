package org.qubership.cloud.actions.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.qubership.cloud.actions.maven.ReleaseNotesGenerator.CommitCategory;
import org.qubership.cloud.actions.maven.ReleaseNotesGenerator.CommitEntry;
import org.qubership.cloud.actions.maven.model.GAV;
import org.qubership.cloud.actions.maven.model.RepositoryConfig;
import org.qubership.cloud.actions.maven.model.RepositoryInfo;
import org.qubership.cloud.actions.maven.model.RepositoryRelease;
import org.qubership.cloud.actions.maven.model.Result;
import org.qubership.cloud.actions.maven.model.VersionTag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReleaseNotesGeneratorTest {

    private final ReleaseNotesGenerator generator = new ReleaseNotesGenerator();

    @Test
    void findPreviousTagEnforcesStrictPrefixNumericSemverAndMergedHistory(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("mono"));

        writeAndCommit(repo, "mod-a/file.txt", "v1", "feat: initial");
        git(repo, "tag", "blue-green-state-monitor-java-1.2.9");

        writeAndCommit(repo, "mod-a/file.txt", "v2", "fix: ten");
        git(repo, "tag", "blue-green-state-monitor-java-1.2.10");
        // Sibling prefix with higher version and pre-release tag must be ignored.
        git(repo, "tag", "blue-green-state-monitor-java-quarkus-parent-9.9.9");
        git(repo, "tag", "blue-green-state-monitor-java-1.2.11-rc1");

        // Create an unmerged higher tag on a separate branch; it must not be picked on main.
        git(repo, "checkout", "-b", "other-line");
        writeAndCommit(repo, "mod-a/file.txt", "other", "feat: other branch");
        git(repo, "tag", "blue-green-state-monitor-java-2.0.0");

        git(repo, "checkout", "main");
        writeAndCommit(repo, "mod-a/file.txt", "v3", "fix: eleven");
        git(repo, "tag", "blue-green-state-monitor-java-1.2.11");

        Optional<String> previous = generator.findPreviousTag(
                repo, "blue-green-state-monitor-java-1.2.11", "blue-green-state-monitor-java");
        assertEquals(Optional.of("blue-green-state-monitor-java-1.2.10"), previous);
    }

    @Test
    void resolveBaseTagUsesSinceTagForFailedDeployRetryAndRejectsInvalidRefs(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("mono"));

        writeAndCommit(repo, "mod-a/file.txt", "base", "feat: base");
        git(repo, "tag", "mod-a-1.0.0");
        git(repo, "tag", "27.1-M1");

        // Simulate a failed-deploy attempt that already pushed a module tag after 27.1-M1.
        writeAndCommit(repo, "mod-a/file.txt", "fix1", "fix: from failed deploy attempt");
        git(repo, "tag", "mod-a-1.0.1");

        writeAndCommit(repo, "mod-a/file.txt", "fix2", "fix: retry commit");
        git(repo, "tag", "mod-a-1.0.2");

        // Without sinceTag, module tag resolution starts from mod-a-1.0.1 (1 commit).
        Optional<String> defaultPrev = generator.resolveBaseTag(repo, "mod-a-1.0.2", "mod-a", null);
        assertEquals(Optional.of("mod-a-1.0.1"), defaultPrev);

        // With sinceTag=27.1-M1, base resolves to mod-a-1.0.0 (highest mod-a tag reachable from 27.1-M1),
        // capturing both commits from the failed attempt and the retry.
        Optional<String> sincePrev = generator.resolveBaseTag(repo, "mod-a-1.0.2", "mod-a", "27.1-M1");
        assertEquals(Optional.of("mod-a-1.0.0"), sincePrev);
        List<CommitEntry> commits = generator.collectCommits(repo, sincePrev.get(), "mod-a-1.0.2", "mod-a");
        assertEquals(2, commits.size());

        // Missing sinceTag and non-tag refs (branch name / HEAD) fail fast.
        assertThrows(IllegalArgumentException.class,
                () -> generator.resolveBaseTag(repo, "mod-a-1.0.2", "mod-a", "27.1-M99"));
        assertThrows(IllegalArgumentException.class,
                () -> generator.resolveBaseTag(repo, "mod-a-1.0.2", "mod-a", "HEAD"));
        assertThrows(IllegalArgumentException.class,
                () -> generator.resolveBaseTag(repo, "mod-a-1.0.2", "mod-a", "main"));

        // Unreachable sinceTag on another branch fails fast.
        git(repo, "checkout", "-b", "side");
        writeAndCommit(repo, "mod-a/file.txt", "side", "feat: side");
        git(repo, "tag", "26.4.1");
        git(repo, "checkout", "main");
        assertThrows(IllegalArgumentException.class,
                () -> generator.resolveBaseTag(repo, "mod-a-1.0.2", "mod-a", "26.4.1"));
    }

    @Test
    void resolveBaseTagPreservesCommitsInModuleSkippedByPartialRelease(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("mono"));

        writeAndCommit(repo, "mod-a/a.txt", "1", "feat: initial a");
        writeAndCommit(repo, "mod-b/b.txt", "1", "feat: initial b");
        git(repo, "tag", "mod-a-1.0.0");
        git(repo, "tag", "mod-b-2.0.0");
        git(repo, "tag", "26.3.0");

        // Commit lands in mod-b before an intervening partial release of mod-a.
        writeAndCommit(repo, "mod-b/b.txt", "2", "fix: mod-b change before partial release (#202)");

        // Partial release 26.3.1 releases only mod-a, placing tag 26.3.1 after #202.
        writeAndCommit(repo, "mod-a/a.txt", "2", "fix: mod-a hotfix");
        git(repo, "tag", "mod-a-1.0.1");
        git(repo, "tag", "26.3.1");

        // Subsequent partial release releases mod-b and a brand-new mod-c.
        writeAndCommit(repo, "mod-b/b.txt", "3", "fix: follow-up in mod-b");
        git(repo, "tag", "mod-b-2.0.1");
        writeAndCommit(repo, "mod-c/c.txt", "1", "feat: brand-new module");
        git(repo, "tag", "mod-c-1.0.0");

        // Highest mod-b tag reachable from 26.3.1 is mod-b-2.0.0, so #202 is preserved.
        Optional<String> modBBase = generator.resolveBaseTag(repo, "mod-b-2.0.1", "mod-b", "26.3.1");
        assertEquals(Optional.of("mod-b-2.0.0"), modBBase);
        List<CommitEntry> modBCommits = generator.collectCommits(repo, modBBase.get(), "mod-b-2.0.1", "mod-b");
        assertEquals(2, modBCommits.size());
        assertTrue(modBCommits.stream().anyMatch(c -> c.subject().contains("#202")), modBCommits.toString());

        // Brand-new mod-c has no prior tag reachable from 26.3.1 -> initial release.
        Optional<String> modCBase = generator.resolveBaseTag(repo, "mod-c-1.0.0", "mod-c", "26.3.1");
        assertEquals(Optional.empty(), modCBase);
    }

    @Test
    void collectCommitsExcludesToolAndMergeCommitsAndRespectsPath(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("mono"));

        writeAndCommit(repo, "mod-a/a.txt", "1", "feat: initial");
        git(repo, "tag", "mod-a-1.0.0");

        // GitHub merge-commit PR: --no-merges skips "Merge pull request #295" and keeps the underlying fix commit.
        git(repo, "checkout", "-b", "feature/side");
        writeAndCommit(repo, "mod-a/a.txt", "2", "fix: internal branch fix");
        git(repo, "checkout", "main");
        git(repo, "merge", "--no-ff", "feature/side", "-m", "Merge pull request #295 from user/feature-side");

        // Commit touching a different module must not appear for mod-a.
        writeAndCommit(repo, "mod-b/b.txt", "1", "feat: unrelated module change");

        // All four automated release-tool commit shapes touching mod-a must be excluded within the tag range.
        writeAndCommit(repo, "mod-a/a.txt", "3", "updating dependencies before release");
        writeAndCommit(repo, "mod-a/a.txt", "4", "[maven-release-plugin] prepare release mod-a-1.0.1");
        writeAndCommit(repo, "mod-a/a.txt", "5", "[maven-release-plugin] prepare for next development iteration");
        writeAndCommit(repo, "mod-a/a.txt", "6", "switch inter-module deps to SNAPSHOT after release");
        git(repo, "tag", "mod-a-1.0.1");

        List<CommitEntry> commits = generator.collectCommits(repo, "mod-a-1.0.0", "mod-a-1.0.1", "mod-a");
        assertEquals(1, commits.size());
        assertEquals("fix: internal branch fix", commits.getFirst().subject());
        assertEquals(CommitCategory.BUG_FIXES, commits.getFirst().category());
    }

    @Test
    void classifyCommitCoversAllCategoriesAndPrecedence() {
        assertEquals(CommitCategory.BREAKING_CHANGES,
                ReleaseNotesGenerator.classifyCommit("feat!: drop legacy endpoint", "", "dev"));
        assertEquals(CommitCategory.BREAKING_CHANGES,
                ReleaseNotesGenerator.classifyCommit("chore(deps)!: major spring upgrade", "", "renovate[bot]"));
        assertEquals(CommitCategory.BREAKING_CHANGES,
                ReleaseNotesGenerator.classifyCommit("fix: change default", "BREAKING CHANGE: port changed", "dev"));

        assertEquals(CommitCategory.DEPENDENCIES,
                ReleaseNotesGenerator.classifyCommit("chore(deps): update maven", "", "dev"));
        assertEquals(CommitCategory.DEPENDENCIES,
                ReleaseNotesGenerator.classifyCommit("fix(deps): bump guava", "", "dev"));
        assertEquals(CommitCategory.DEPENDENCIES,
                ReleaseNotesGenerator.classifyCommit("update dependencies", "", "renovate[bot]"));

        assertEquals(CommitCategory.FEATURES,
                ReleaseNotesGenerator.classifyCommit("feat(client): add m2m support", "", "dev"));
        assertEquals(CommitCategory.BUG_FIXES,
                ReleaseNotesGenerator.classifyCommit("fix: handle null token", "", "dev"));
        assertEquals(CommitCategory.BUG_FIXES,
                ReleaseNotesGenerator.classifyCommit("perf: reuse buffer", "", "dev"));
        assertEquals(CommitCategory.BUG_FIXES,
                ReleaseNotesGenerator.classifyCommit("revert: undo timeout change", "", "dev"));
        assertEquals(CommitCategory.OTHER,
                ReleaseNotesGenerator.classifyCommit("docs: update README", "", "dev"));

        for (String toolMsg : List.of(
                "[maven-release-plugin] prepare release foo-1.0.0",
                "updating dependencies before release",
                "chore(deps): switch inter-module deps to SNAPSHOT after release")) {
            assertTrue(ReleaseNotesGenerator.isToolCommit(toolMsg), toolMsg);
        }
        for (String regularMsg : List.of(
                "fix: preserve snapshot behavior",
                "fix: do not switch inter-module deps to SNAPSHOT on LTS")) {
            assertFalse(ReleaseNotesGenerator.isToolCommit(regularMsg), regularMsg);
        }
    }

    @Test
    void generateIncludesMultiModuleCommitInEachAffectedModuleAndSupportsPartialRelease(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("test").resolve("mono"));

        writePom(repo, "mod-a", "com.example", "mod-a", "1.0.0-SNAPSHOT");
        writePom(repo, "mod-b", "com.example", "mod-b", "1.0.0-SNAPSHOT");
        writePom(repo, "mod-c", "com.example", "mod-c", "1.0.0-SNAPSHOT");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "chore: initial modules");
        git(repo, "tag", "mod-a-1.0.0");
        git(repo, "tag", "mod-b-1.0.0");
        git(repo, "tag", "mod-c-1.0.0");

        // Single commit touching both mod-a and mod-b must appear under BOTH modules.
        Files.writeString(repo.resolve("mod-a/shared.txt"), "a");
        Files.writeString(repo.resolve("mod-b/shared.txt"), "b");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "feat: shared change across mod-a and mod-b (#101)");

        // Dependency update touching mod-a only.
        writeAndCommit(repo, "mod-a/deps.txt", "dep", "chore(deps): bump jackson (#102)");

        // Tool-only commit on mod-c.
        writeAndCommit(repo, "mod-c/pom.xml", pomXml("com.example", "mod-c", "1.0.1"),
                "[maven-release-plugin] prepare release mod-c-1.0.1");
        git(repo, "tag", "mod-a-1.0.1");
        git(repo, "tag", "mod-b-1.0.1");
        git(repo, "tag", "mod-c-1.0.1");

        RepositoryRelease relA = buildRelease(tempDir, "mono", "mod-a", "com.example", "mod-a", "1.0.1", "mod-a-1.0.1");
        RepositoryRelease relB = buildRelease(tempDir, "mono", "mod-b", "com.example", "mod-b", "1.0.1", "mod-b-1.0.1");
        RepositoryRelease relC = buildRelease(tempDir, "mono", "mod-c", "com.example", "mod-c", "1.0.1", "mod-c-1.0.1");

        // Full release: shared commit appears in both mod-a and mod-b; mod-c has no functional changes.
        Result fullResult = new Result();
        fullResult.setReleases(List.of(relC, relA, relB));
        String fullMd = generator.generate(fullResult);

        assertTrue(fullMd.contains("| `mod-a` | `1.0.1` | `mod-a-1.0.0` | `mod-a-1.0.1` | 1 functional change, 1 deps |"), fullMd);
        assertTrue(fullMd.contains("| `mod-b` | `1.0.1` | `mod-b-1.0.0` | `mod-b-1.0.1` | 1 functional change |"), fullMd);
        assertTrue(fullMd.contains("| `mod-c` | `1.0.1` | `mod-c-1.0.0` | `mod-c-1.0.1` | No functional changes |"), fullMd);
        assertTrue(fullMd.contains("### `mod-a` (`mod-a-1.0.1`)"), fullMd);
        assertTrue(fullMd.contains("### `mod-b` (`mod-b-1.0.1`)"), fullMd);
        assertFalse(fullMd.contains("### `mod-c`"), fullMd);
        assertTrue(fullMd.contains("<summary>Dependencies (1)</summary>"), fullMd);

        int modAStart = fullMd.indexOf("### `mod-a` (`mod-a-1.0.1`)");
        int modBStart = fullMd.indexOf("### `mod-b` (`mod-b-1.0.1`)");
        String modASection = fullMd.substring(modAStart, modBStart);
        String modBSection = fullMd.substring(modBStart);
        assertTrue(modASection.contains("- feat: shared change across mod-a and mod-b (#101)"), modASection);
        assertTrue(modASection.contains("- chore(deps): bump jackson (#102)"), modASection);
        assertTrue(modBSection.contains("- feat: shared change across mod-a and mod-b (#101)"), modBSection);
        assertFalse(modBSection.contains("bump jackson"), modBSection);

        // Partial release (only mod-c): renders all-empty notice without leaking mod-a/mod-b commits.
        Result partialEmpty = new Result();
        partialEmpty.setReleases(List.of(relC));
        String emptyMd = generator.generate(partialEmpty);
        assertTrue(emptyMd.contains("_No functional or dependency changes detected in the released modules._"), emptyMd);
        assertFalse(emptyMd.contains("shared change"), emptyMd);
    }

    @Test
    void generateSupportsSingleModuleRepoDryRunHeaderAndHtmlEscaping(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("test").resolve("service"));

        writePom(repo, "", "com.example", "config-server", "1.2.3-SNAPSHOT");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "feat: initial service");
        git(repo, "tag", "v1.2.3");

        writeAndCommit(repo, "src.txt", "1", "fix: return List<String> instead of `Map<K,V>` and handle </details>");
        git(repo, "tag", "1.2.4");

        RepositoryRelease rel = buildRelease(tempDir, "service", "", "com.example", "config-server", "1.2.4", "1.2.4");
        Result result = new Result();
        result.setDryRun(true);
        result.setReleases(List.of(rel));

        String md = generator.generate(result);
        assertTrue(md.contains("## Released Modules [DRY RUN]"), md);
        assertTrue(md.contains("| `config-server` | `1.2.4` | `v1.2.3` | `1.2.4` | 1 functional change |"), md);
        assertTrue(md.contains("List&lt;String&gt;"), md);
        assertTrue(md.contains("`Map<K,V>`"), md);
        assertTrue(md.contains("&lt;/details&gt;"), md);
    }

    @Test
    void generateHandlesInitialReleaseWithNoPreviousTag(@TempDir Path tempDir) throws Exception {
        Path repo = initGitRepo(tempDir.resolve("test").resolve("fresh"));

        writePom(repo, "mod-a", "com.example", "mod-a", "1.0.0");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "feat: initial module release");
        git(repo, "tag", "mod-a-1.0.0");

        RepositoryRelease rel = buildRelease(tempDir, "fresh", "mod-a", "com.example", "mod-a", "1.0.0", "mod-a-1.0.0");
        Result result = new Result();
        result.setReleases(List.of(rel));

        String md = generator.generate(result);
        assertTrue(md.contains("| `mod-a` | `1.0.0` | _initial_ | `mod-a-1.0.0` | 1 functional change |"), md);
        assertTrue(md.contains("feat: initial module release"), md);
    }

    @Test
    void generateRejectsShallowRepository(@TempDir Path tempDir) throws Exception {
        Path origin = initGitRepo(tempDir.resolve("origin-repo"));
        writePom(origin, "mod-a", "com.example", "mod-a", "1.0.0");
        git(origin, "add", ".");
        git(origin, "commit", "-m", "feat: first");
        writeAndCommit(origin, "mod-a/a.txt", "2", "fix: second");
        git(origin, "tag", "mod-a-1.0.1");

        Path shallow = tempDir.resolve("test").resolve("shallow-mono");
        Files.createDirectories(shallow.getParent());
        git(tempDir, "clone", "--depth", "1", origin.toUri().toString(), shallow.toAbsolutePath().toString());

        RepositoryRelease rel = buildRelease(tempDir, "shallow-mono", "mod-a", "com.example", "mod-a", "1.0.1", "mod-a-1.0.1");
        Result result = new Result();
        result.setReleases(List.of(rel));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> generator.generate(result));
        assertTrue(ex.getMessage().contains("shallow clone"), ex.getMessage());
    }

    @Test
    void generateRejectsNullOrEmptyResult() {
        assertThrows(NullPointerException.class, () -> generator.generate(null));
        Result nullReleases = new Result();
        assertThrows(IllegalArgumentException.class, () -> generator.generate(nullReleases));
        Result empty = new Result();
        empty.setReleases(List.of());
        assertThrows(IllegalArgumentException.class, () -> generator.generate(empty));
    }

    private static RepositoryRelease buildRelease(
            Path baseDir, String repoDirName, String pomFolder,
            String groupId, String artifactId, String version, String tag) {
        RepositoryConfig cfg = RepositoryConfig.builder("https://github.com/test/" + repoDirName)
                .branch("main")
                .pomFolder(pomFolder)
                .build();
        RepositoryInfo info = new RepositoryInfo(cfg, baseDir.toString());
        RepositoryRelease release = new RepositoryRelease();
        release.setRepository(info);
        release.setVersionTag(new VersionTag(version, tag));
        release.setGavs(List.of(new GAV(groupId, artifactId, version)));
        return release;
    }

    private static Path initGitRepo(Path dir) throws Exception {
        Files.createDirectories(dir);
        git(dir, "init", "-b", "main");
        git(dir, "config", "user.name", "Test User");
        git(dir, "config", "user.email", "test@example.com");
        return dir;
    }

    private static void writeAndCommit(Path repo, String relativePath, String content, String message) throws Exception {
        Path target = repo.resolve(relativePath);
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Files.writeString(target, content, StandardCharsets.UTF_8);
        git(repo, "add", relativePath);
        git(repo, "commit", "-m", message);
    }

    private static void writePom(Path repo, String folder, String groupId, String artifactId, String version) throws IOException {
        Path pom = folder.isBlank() ? repo.resolve("pom.xml") : repo.resolve(folder).resolve("pom.xml");
        Files.createDirectories(pom.getParent());
        Files.writeString(pom, pomXml(groupId, artifactId, version), StandardCharsets.UTF_8);
    }

    private static String pomXml(String groupId, String artifactId, String version) {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>%s</groupId>
                    <artifactId>%s</artifactId>
                    <version>%s</version>
                </project>
                """.formatted(groupId, artifactId, version);
    }

    private static void git(Path repo, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repo.toAbsolutePath().toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("git failed (" + code + "): " + String.join(" ", cmd) + "\n" + output);
        }
    }
}
