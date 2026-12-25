package org.qubership.cloud.actions.maven;

import org.qubership.cloud.actions.maven.model.RepositoryInfo;
import org.qubership.cloud.actions.maven.model.RepositoryRelease;
import org.qubership.cloud.actions.maven.model.Result;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates aggregated Markdown release notes for Maven modules released in a bulk release run.
 *
 * <p>For each released module, collects {@code --no-merges} commits restricted to the module's
 * {@code pomFolder} between the resolved base tag and the module's newly created release tag,
 * excludes automated release-tool commits, classifies the remaining commits, and renders a summary
 * table followed by per-module change sections.
 */
public class ReleaseNotesGenerator {

    private static final String FIELD_SEP = "\u001f";
    private static final String RECORD_SEP = "\u001e";

    private static final Pattern BREAKING_HEADER_PATTERN =
            Pattern.compile("^[a-zA-Z]+(?:\\([^)]*\\))?!:\\s*.*");
    private static final Pattern BREAKING_FOOTER_PATTERN =
            Pattern.compile("(?m)^BREAKING[ -]CHANGE:");
    private static final Pattern DEPS_HEADER_PATTERN =
            Pattern.compile("^(?:chore|fix|build)\\(deps(?:-[^)]*)?\\):\\s*.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern FEAT_HEADER_PATTERN =
            Pattern.compile("^feat(?:\\([^)]*\\))?:\\s*.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIX_HEADER_PATTERN =
            Pattern.compile("^(?:fix|perf|revert)(?:\\([^)]*\\))?:\\s*.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAPSHOT_SWITCH_TOOL_PATTERN =
            Pattern.compile("^(?:chore\\(deps\\):\\s*)?switch inter-module deps to snapshot\\b.*", Pattern.CASE_INSENSITIVE);
    private static final Set<String> BOT_AUTHORS = Set.of("renovate[bot]", "dependabot[bot]");

    /** Category assigned to a non-tool commit in rendered release notes. */
    public enum CommitCategory {
        BREAKING_CHANGES("Breaking Changes"),
        FEATURES("Features"),
        BUG_FIXES("Bug Fixes"),
        OTHER("Other"),
        DEPENDENCIES("Dependencies");

        private final String heading;

        CommitCategory(String heading) {
            this.heading = heading;
        }

        public String heading() {
            return heading;
        }
    }

    /** Single non-tool commit parsed from {@code git log}. */
    public record CommitEntry(String sha, String author, String subject, String body, CommitCategory category) {
        public String shortSha() {
            return sha.length() > 9 ? sha.substring(0, 9) : sha;
        }
    }

    /** Resolved release notes data for one released module. */
    public record ModuleNotes(
            String displayName,
            String previousTag,
            String newTag,
            String version,
            List<CommitEntry> commits) {

        public long functionalChangeCount() {
            return commits.stream().filter(c -> c.category() != CommitCategory.DEPENDENCIES).count();
        }

        public long dependencyChangeCount() {
            return commits.stream().filter(c -> c.category() == CommitCategory.DEPENDENCIES).count();
        }
    }

    private record SemverTag(String tag, int major, int minor, int patch) implements Comparable<SemverTag> {
        @Override
        public int compareTo(SemverTag other) {
            int cmp = Integer.compare(this.major, other.major);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(this.minor, other.minor);
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare(this.patch, other.patch);
        }
    }

    private record CommandOutput(int exitCode, String stdout, String stderr) {
    }

    /**
     * Generates Markdown release notes for all modules in {@code result}, resolving each module's
     * previous semver tag independently.
     *
     * @param result completed bulk-release result
     * @return Markdown release notes
     */
    public String generate(Result result) {
        return generate(result, null);
    }

    /**
     * Generates Markdown release notes for all modules in {@code result}.
     *
     * @param result completed bulk-release result
     * @param sinceTag optional aggregated release tag used to bound per-module base tag discovery:
     *                 for each module, selects its highest semver tag reachable from {@code sinceTag}
     *                 instead of {@code newTag^}; must exist as a tag and be an ancestor of each
     *                 module's new tag when non-blank
     * @return Markdown release notes
     * @throws NullPointerException     if {@code result} is null
     * @throws IllegalArgumentException if {@code result} has no releases, or {@code sinceTag} does not
     *                                  exist or is not an ancestor of a module's release tag
     * @throws IllegalStateException    if a repository is a shallow clone or a {@code git} command fails
     */
    public String generate(Result result, String sinceTag) {
        Objects.requireNonNull(result, "result must not be null");
        List<RepositoryRelease> releases = result.getReleases();
        if (releases == null || releases.isEmpty()) {
            throw new IllegalArgumentException("result contains no released modules");
        }

        String normalizedSinceTag = (sinceTag == null || sinceTag.isBlank()) ? null : sinceTag.trim();
        List<ModuleNotes> moduleNotes = new ArrayList<>();
        for (RepositoryRelease release : releases) {
            moduleNotes.add(buildModuleNotes(release, normalizedSinceTag));
        }
        moduleNotes.sort(Comparator.comparing(ModuleNotes::displayName));
        return renderMarkdown(moduleNotes, result.isDryRun());
    }

    ModuleNotes buildModuleNotes(RepositoryRelease release, String sinceTag) {
        RepositoryInfo repo = Objects.requireNonNull(release.getRepository(), "release.repository must not be null");
        Objects.requireNonNull(release.getVersionTag(), "release.versionTag must not be null");

        Path repoDir = Path.of(repo.getBaseDir(), repo.getDir());
        assertFullHistory(repoDir);
        String pomFolder = repo.getPomFolder() == null ? "" : repo.getPomFolder().trim();
        String newTag = release.getVersionTag().tag();
        String version = release.getVersionTag().version();
        String tagPrefix = (!pomFolder.isBlank() && repo.getBaseModule() != null)
                ? repo.getBaseModule().getArtifactId()
                : "";
        String displayName = !pomFolder.isBlank()
                ? pomFolder
                : (repo.getBaseModule() != null ? repo.getBaseModule().getArtifactId() : repo.getDir());

        String previousTag = resolveBaseTag(repoDir, newTag, tagPrefix, sinceTag).orElse(null);
        List<CommitEntry> commits = collectCommits(repoDir, previousTag, newTag, pomFolder);
        return new ModuleNotes(displayName, previousTag, newTag, version, commits);
    }

    /**
     * Resolves the base tag for {@code newTag}. When {@code sinceTag} is non-blank, validates that
     * {@code refs/tags/<sinceTag>} exists and is an ancestor of {@code newTag}, then finds the highest
     * semver tag matching {@code tagPrefix} merged into {@code sinceTag}; otherwise finds the highest
     * matching semver tag merged into {@code newTag^}.
     */
    Optional<String> resolveBaseTag(Path repoDir, String newTag, String tagPrefix, String sinceTag) {
        if (sinceTag != null && !sinceTag.isBlank()) {
            String tagRef = "refs/tags/" + sinceTag;
            CommandOutput verify = runGit(repoDir, "rev-parse", "--verify", "--quiet", tagRef + "^{commit}");
            if (verify.exitCode() != 0) {
                throw new IllegalArgumentException(
                        "Base tag '" + sinceTag + "' does not exist in repository " + repoDir);
            }
            String sinceSha = verify.stdout().trim();
            CommandOutput ancestor = runGit(repoDir, "merge-base", "--is-ancestor",
                    sinceSha, newTag + "^{commit}");
            if (ancestor.exitCode() == 1) {
                throw new IllegalArgumentException(
                        "Base tag '" + sinceTag + "' is not an ancestor of release tag '" + newTag + "'");
            }
            if (ancestor.exitCode() != 0) {
                throw new IllegalStateException(
                        "git merge-base failed for '" + sinceTag + "' and '" + newTag + "': " + ancestor.stderr().trim());
            }
            return findHighestSemverTagMergedInto(repoDir, sinceSha, newTag, tagPrefix);
        }
        return findPreviousTag(repoDir, newTag, tagPrefix);
    }

    /**
     * Finds the highest semver tag merged into {@code newTag^} that strictly matches {@code tagPrefix}.
     *
     * <p>Uses a strict regex anchored to {@code tagPrefix} rather than a glob so sibling prefixes
     * (such as {@code foo-1.0.0} and {@code foo-quarkus-1.0.0}) never collide.
     */
    Optional<String> findPreviousTag(Path repoDir, String newTag, String tagPrefix) {
        CommandOutput parentCheck = runGit(repoDir, "rev-parse", "--verify", "--quiet", newTag + "^{commit}^");
        if (parentCheck.exitCode() != 0) {
            return Optional.empty();
        }
        return findHighestSemverTagMergedInto(repoDir, newTag + "^{commit}^", newTag, tagPrefix);
    }

    private Optional<String> findHighestSemverTagMergedInto(
            Path repoDir, String commitRef, String excludeTag, String tagPrefix) {
        CommandOutput tagsOutput = runGit(repoDir, "tag", "--merged", commitRef);
        if (tagsOutput.exitCode() != 0) {
            throw new IllegalStateException(
                    "git tag --merged failed for " + commitRef + ": " + tagsOutput.stderr().trim());
        }

        Pattern pattern = (tagPrefix == null || tagPrefix.isBlank())
                ? Pattern.compile("^v?(\\d+)\\.(\\d+)\\.(\\d+)$")
                : Pattern.compile("^" + Pattern.quote(tagPrefix) + "-(\\d+)\\.(\\d+)\\.(\\d+)$");

        return tagsOutput.stdout().lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.equals(excludeTag))
                .map(tag -> parseSemverTag(tag, pattern))
                .flatMap(Optional::stream)
                .max(Comparator.naturalOrder())
                .map(SemverTag::tag);
    }

    /**
     * Collects {@code --no-merges} non-tool commits between {@code previousTag} (exclusive) and
     * {@code newTag} (inclusive), optionally restricted to {@code pomFolder}.
     */
    List<CommitEntry> collectCommits(Path repoDir, String previousTag, String newTag, String pomFolder) {
        String range = (previousTag == null || previousTag.isBlank())
                ? newTag + "^{commit}"
                : "refs/tags/" + previousTag + "^{commit}.." + newTag + "^{commit}";

        List<String> args = new ArrayList<>();
        args.add("log");
        args.add("--no-merges");
        args.add("--format=%H%x1f%an%x1f%s%x1f%b%x1e");
        args.add(range);
        if (pomFolder != null && !pomFolder.isBlank()) {
            args.add("--");
            args.add(pomFolder);
        }

        CommandOutput output = runGit(repoDir, args.toArray(String[]::new));
        if (output.exitCode() != 0) {
            throw new IllegalStateException(
                    "git log failed for range " + range + ": " + output.stderr().trim());
        }

        List<CommitEntry> entries = new ArrayList<>();
        for (String record : output.stdout().split(RECORD_SEP)) {
            String trimmed = record.stripLeading();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] fields = trimmed.split(FIELD_SEP, -1);
            if (fields.length < 3) {
                continue;
            }
            String sha = fields[0].trim();
            String author = fields[1].trim();
            String subject = fields[2].trim();
            String body = fields.length > 3 ? fields[3].trim() : "";
            if (sha.isEmpty() || isToolCommit(subject)) {
                continue;
            }
            entries.add(new CommitEntry(sha, author, subject, body, classifyCommit(subject, body, author)));
        }
        return entries;
    }

    /** Returns {@code true} if {@code subject} is an automated release-tool commit. */
    public static boolean isToolCommit(String subject) {
        if (subject == null) {
            return false;
        }
        String trimmed = subject.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return trimmed.startsWith("[maven-release-plugin]")
                || lower.startsWith("updating dependencies before release")
                || SNAPSHOT_SWITCH_TOOL_PATTERN.matcher(trimmed).matches();
    }

    /** Classifies a commit by Conventional Commit header, body, and author. */
    public static CommitCategory classifyCommit(String subject, String body, String author) {
        String safeSubject = subject == null ? "" : subject.trim();
        String safeBody = body == null ? "" : body;
        String safeAuthor = author == null ? "" : author.trim().toLowerCase(Locale.ROOT);

        if (BREAKING_HEADER_PATTERN.matcher(safeSubject).matches()
                || BREAKING_FOOTER_PATTERN.matcher(safeBody).find()) {
            return CommitCategory.BREAKING_CHANGES;
        }
        if (DEPS_HEADER_PATTERN.matcher(safeSubject).matches() || BOT_AUTHORS.contains(safeAuthor)) {
            return CommitCategory.DEPENDENCIES;
        }
        if (FEAT_HEADER_PATTERN.matcher(safeSubject).matches()) {
            return CommitCategory.FEATURES;
        }
        if (FIX_HEADER_PATTERN.matcher(safeSubject).matches()) {
            return CommitCategory.BUG_FIXES;
        }
        return CommitCategory.OTHER;
    }

    /** Renders the summary table and per-module sections as GitHub-flavored Markdown. */
    public static String renderMarkdown(List<ModuleNotes> modules, boolean dryRun) {
        StringBuilder sb = new StringBuilder();
        if (dryRun) {
            sb.append("## Released Modules [DRY RUN]\n\n");
        } else {
            sb.append("## Released Modules\n\n");
        }
        sb.append("| Module | Version | Previous Tag | Tag | Changes |\n");
        sb.append("| --- | --- | --- | --- | --- |\n");
        for (ModuleNotes module : modules) {
            String prevCell = module.previousTag() == null ? "_initial_" : "`" + module.previousTag() + "`";
            String changesSummary = formatChangesSummary(module);
            sb.append("| `").append(module.displayName()).append("` | `")
                    .append(module.version()).append("` | ")
                    .append(prevCell).append(" | `")
                    .append(module.newTag()).append("` | ")
                    .append(changesSummary).append(" |\n");
        }

        List<ModuleNotes> withChanges = modules.stream()
                .filter(m -> !m.commits().isEmpty())
                .toList();
        if (withChanges.isEmpty()) {
            sb.append("\n_No functional or dependency changes detected in the released modules._\n");
            return sb.toString();
        }

        sb.append("\n## What's Changed\n");
        for (ModuleNotes module : withChanges) {
            sb.append("\n### `").append(module.displayName()).append("` (`").append(module.newTag()).append("`)\n");
            Map<CommitCategory, List<CommitEntry>> grouped = groupByCategory(module.commits());
            for (CommitCategory category : List.of(
                    CommitCategory.BREAKING_CHANGES,
                    CommitCategory.FEATURES,
                    CommitCategory.BUG_FIXES,
                    CommitCategory.OTHER)) {
                List<CommitEntry> items = grouped.getOrDefault(category, List.of());
                if (items.isEmpty()) {
                    continue;
                }
                sb.append("\n#### ").append(category.heading()).append("\n\n");
                for (CommitEntry entry : items) {
                    sb.append("- ").append(escapeHtmlOutsideBackticks(entry.subject()))
                            .append(" (`").append(entry.shortSha()).append("`)\n");
                }
            }
            List<CommitEntry> deps = grouped.getOrDefault(CommitCategory.DEPENDENCIES, List.of());
            if (!deps.isEmpty()) {
                sb.append("\n<details>\n<summary>Dependencies (").append(deps.size()).append(")</summary>\n\n");
                for (CommitEntry entry : deps) {
                    sb.append("- ").append(escapeHtmlOutsideBackticks(entry.subject()))
                            .append(" (`").append(entry.shortSha()).append("`)\n");
                }
                sb.append("\n</details>\n");
            }
        }
        return sb.toString();
    }

    private static void assertFullHistory(Path repoDir) {
        CommandOutput shallow = runGit(repoDir, "rev-parse", "--is-shallow-repository");
        if (shallow.exitCode() != 0) {
            throw new IllegalStateException(
                    "git rev-parse --is-shallow-repository failed for " + repoDir + ": " + shallow.stderr().trim());
        }
        if ("true".equalsIgnoreCase(shallow.stdout().trim())) {
            throw new IllegalStateException(
                    "Repository " + repoDir + " is a shallow clone; full history is required to generate release notes");
        }
    }

    static String escapeHtmlOutsideBackticks(String text) {
        if (text == null || (text.indexOf('<') < 0 && text.indexOf('>') < 0)) {
            return text == null ? "" : text;
        }
        StringBuilder out = new StringBuilder(text.length() + 8);
        boolean inCode = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '`') {
                inCode = !inCode;
                out.append(c);
            } else if (!inCode && c == '<') {
                out.append("&lt;");
            } else if (!inCode && c == '>') {
                out.append("&gt;");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String formatChangesSummary(ModuleNotes module) {
        long functional = module.functionalChangeCount();
        long deps = module.dependencyChangeCount();
        if (functional == 0 && deps == 0) {
            return "No functional changes";
        }
        if (functional == 0) {
            return deps + (deps == 1 ? " dependency update" : " dependency updates");
        }
        String funcText = functional + (functional == 1 ? " functional change" : " functional changes");
        if (deps == 0) {
            return funcText;
        }
        return funcText + ", " + deps + " deps";
    }

    private static Map<CommitCategory, List<CommitEntry>> groupByCategory(List<CommitEntry> commits) {
        Map<CommitCategory, List<CommitEntry>> grouped = new EnumMap<>(CommitCategory.class);
        for (CommitEntry commit : commits) {
            grouped.computeIfAbsent(commit.category(), k -> new ArrayList<>()).add(commit);
        }
        return grouped;
    }

    private static Optional<SemverTag> parseSemverTag(String tag, Pattern pattern) {
        Matcher m = pattern.matcher(tag);
        if (!m.matches()) {
            return Optional.empty();
        }
        return Optional.of(new SemverTag(
                tag,
                Integer.parseInt(m.group(1)),
                Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3))));
    }

    private static CommandOutput runGit(Path repoDir, String... args) {
        List<String> command = new ArrayList<>(args.length + 3);
        command.add("git");
        command.add("-C");
        command.add(repoDir.toAbsolutePath().toString());
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command);
        try {
            Process process = pb.start();
            var stderrFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return process.getErrorStream().readAllBytes();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            byte[] stdoutBytes = process.getInputStream().readAllBytes();
            byte[] stderrBytes = stderrFuture.join();
            int exitCode = process.waitFor();
            return new CommandOutput(
                    exitCode,
                    new String(stdoutBytes, StandardCharsets.UTF_8),
                    new String(stderrBytes, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to execute git command: " + String.join(" ", command), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while executing git command: " + String.join(" ", command), e);
        }
    }
}
