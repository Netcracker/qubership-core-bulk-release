package org.qubership.cloud.actions.maven;

import lombok.extern.slf4j.Slf4j;
import org.qubership.cloud.actions.maven.model.*;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.stream.Collectors;

@CommandLine.Command(description = "maven bulk release cli")
@Slf4j
public class MavenBulkReleaseCli implements Runnable {

    @CommandLine.Option(names = {"--gitURL"}, required = true, description = "git host")
    private String gitURL;

    @CommandLine.Option(names = {"--gitUsername"}, required = true, description = "git username")
    private String gitUsername;

    @CommandLine.Option(names = {"--gitEmail"}, required = true, description = "git email")
    private String gitEmail;

    @CommandLine.Option(names = {"--gitPassword"}, required = true, description = "git password")
    private String gitPassword;

    @CommandLine.Option(names = {"--checkoutParallelism"}, description = "checkout parallelism")
    private int checkoutParallelism = 1;

    @CommandLine.Option(names = {"--gitPrintProgress"}, description = "use git progress monitor")
    private boolean gitPrintProgress = false;

    @CommandLine.Option(names = {"--baseDir"}, required = true, description = "base directory to write result to")
    private String baseDir;

    @CommandLine.Option(names = {"--repository"},
            description = "comma seperated list of git urls to all repositories which depend on each other and can be bulk released",
            converter = RepositoryConfigConverter.class)
    private List<RepositoryConfig> repositories = new ArrayList<>();

    @CommandLine.Option(names = {"--repositoriesFile"}, split = ",", description = """
            File with new-line seperated repositories in format: '{url}[branch={branch}]' to be used for building 'repositories' and their
            fields of the renovate config""",
            converter = RepositoriesFileConfigConverter.class)
    private List<RepositoryConfig> repositoriesFromFile = new ArrayList<>();

    @CommandLine.Option(names = {"--repositoryToReleaseFrom"},
            description = "git url which was changed and need to be released. Repositories which use it directly or indirectly will be released as well",
            converter = RepositoryConfigConverter.class)
    private Set<RepositoryConfig> repositoriesToReleaseFrom = Set.of();

    @CommandLine.Option(names = {"--gavs"}, split = "\\s*,\\s*",
            description = "comma seperated list of GAVs to update dependencies from pom.xml files to")
    private Set<String> gavs = new HashSet<>();

    @CommandLine.Option(names = {"--skipTests"}, arity = "0", defaultValue = "false", description = "skip tests run by release:prepare mvn command")
    private boolean skipTests;

    @CommandLine.Option(names = {"--logsToConsole"}, arity = "0", defaultValue = "false", description = "print logs to console. Warning! use only for single repository release to avoid exceeding the console output limit")
    private boolean logsToConsole;

    @CommandLine.Option(names = {"--runParallelism"}, defaultValue = "1",
            description = "perform release command for each repository from the same level in parallel with specified concurrency or the number of repose in the same level")
    private int runParallelism;

    @CommandLine.Option(names = {"--dryRun"}, arity = "0", defaultValue = "false", description = """
            if specified:
            1. only run release:prepare mvn command in each repository updating dependencies with versions from artifacts in dependent repositories
            if not specified:
            1. push git updates to origin
            2. deploy artifacts to distribution repository by release:perform mvn command
            """)
    private boolean dryRun;

    @CommandLine.Option(names = {"--switchInterModuleDepsToSnapshot"}, arity = "0", defaultValue = "false",
            description = "after a full release from main, rewrite all inter-module dependencies in main back to the current SNAPSHOT versions so trunk keeps developing against SNAPSHOTs")
    private boolean switchInterModuleDepsToSnapshot;

    @CommandLine.Option(names = {"--mavenAltDeploymentRepository"},
            description = "altDeploymentRepository to pass to release:perform mvn command to override deploymentRepository to deploy artifacts to")
    private String mavenAltDeploymentRepository;

    @CommandLine.Option(names = {"--versionIncrementType"}, type = VersionIncrementType.class,
            description = "'altDeploymentRepository' to pass to release:perform mvn command to override deploymentRepository to deploy artifacts to")
    private VersionIncrementType versionIncrementType = VersionIncrementType.PATCH;

    @CommandLine.Option(names = {"--javaVersionToJavaHomeEnv"}, split = "\\s*,\\s*",
            description = "comma seperated list of javaVersion=JAVA_HOME mappings")
    private Map<String, String> javaVersionToJavaHomeEnv = Map.of();

    @CommandLine.Option(names = {"--mavenUser"}, description = "maven username to use to login to remote repository")
    private String mavenUser;

    @CommandLine.Option(names = {"--mavenPassword"}, description = "maven password to use to login to remote repository")
    private String mavenPassword;

    @CommandLine.Option(names = {"--mavenLocalRepoPath"}, description = "custom path to maven local repository")
    private String mavenLocalRepoPath = "${user.home}/.m2/repository";

    @CommandLine.Option(names = {"--mavenDeployArtifacts"}, defaultValue = "true", description = "if artifacts should be deployed by maven release process or not")
    private boolean mavenDeployArtifacts = true;

    @CommandLine.Option(names = {"--summaryFile"}, description = "File path to save summary to")
    private String summaryFile;

    @CommandLine.Option(names = {"--resultOutputFile"}, description = "File path to save result GAVs to")
    private String resultOutputFile;

    @CommandLine.Option(names = {"--dependencyGraphFile"}, description = "File path to save dependencies graph in DOT format")
    private String dependencyGraphFile;

    @CommandLine.Option(names = {"--gavsResultFile"}, description = "File path to save released GAVs to")
    private String gavsResultFile;

    @CommandLine.Option(names = {"--releaseNotesFile"}, description = "File path to save Markdown release notes to")
    private String releaseNotesFile;

    @CommandLine.Option(names = {"--releaseNotesSinceTag"}, description = "Optional aggregated release tag used to resolve each module's highest reachable semver base tag instead of <newTag>^")
    private String releaseNotesSinceTag;

    public static void main(String... args) {
        CommandLine commandLine = new CommandLine(new MavenBulkReleaseCli());
        commandLine.registerConverter(VersionIncrementType.class, v -> VersionIncrementType.valueOf(v.toUpperCase()));
        int exitCode = commandLine.execute(args);
        System.exit(exitCode);
    }

    @Override
    public void run() {
        try {
            repositories.addAll(repositoriesFromFile);

            if (repositories.stream()
                    .filter(Objects::nonNull)
                    .toList().isEmpty()) {
                throw new IllegalArgumentException("repositories cannot be empty");
            }

            boolean generateReleaseNotes = releaseNotesFile != null && !releaseNotesFile.isBlank();
            if (!generateReleaseNotes && releaseNotesSinceTag != null && !releaseNotesSinceTag.isBlank()) {
                throw new IllegalArgumentException("--releaseNotesSinceTag requires --releaseNotesFile");
            }

            GitConfig gitConfig = GitConfig.builder()
                    .url(gitURL)
                    .username(gitUsername)
                    .email(gitEmail)
                    .password(gitPassword)
                    .checkoutParallelism(checkoutParallelism)
                    .printProgress(gitPrintProgress)
                    .fullHistory(generateReleaseNotes)
                    .build();

            MavenConfig mavenConfig = MavenConfig.builder()
                    .user(mavenUser)
                    .password(mavenPassword)
                    .altDeploymentRepository(mavenAltDeploymentRepository)
                    .localRepositoryPath(mavenLocalRepoPath)
                    .deployArtifacts(mavenDeployArtifacts)
                    .build();

            gavs = this.gavs.stream().filter(gav -> !gav.isBlank()).collect(Collectors.toSet());

            repositoriesToReleaseFrom = repositoriesToReleaseFrom.stream()
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            Config config = Config.builder(baseDir, gitConfig, mavenConfig, repositories)
                    .repositoriesToReleaseFrom(repositoriesToReleaseFrom)
                    .versionIncrementType(versionIncrementType)
                    .javaVersionToJavaHomeEnv(javaVersionToJavaHomeEnv)
                    .gavs(gavs)
                    .skipTests(skipTests)
                    .dryRun(dryRun)
                    .switchInterModuleDepsToSnapshot(switchInterModuleDepsToSnapshot)
                    .generateReleaseNotes(generateReleaseNotes)
                    .releaseNotesSinceTag(releaseNotesSinceTag)
                    .runParallelism(runParallelism)
                    .logsToConsole(logsToConsole)
                    .build();

            Result result = new ReleaseRunner().release(config);
            if (summaryFile != null && !summaryFile.isBlank()) {
                // write summary
                try {
                    Path summaryPath = Paths.get(summaryFile);
                    String md = ReleaseSummary.md(result);
                    log.info("Writing to {} summary:\n{}", summaryPath, md);
                    Files.writeString(summaryPath, md, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                } catch (Exception e) {
                    log.error("Failed to write summary to file {}", summaryFile, e);
                }
            }
            if (resultOutputFile != null && !resultOutputFile.isBlank()) {
                // write the result
                try {
                    Path resultPath = Paths.get(resultOutputFile);
                    String gavsResult = ReleaseSummary.gavs(result);
                    log.info("Writing to {} result:\n{}", resultPath, gavsResult.replaceAll(",", "\n"));
                    Files.writeString(resultPath, String.format("result=%s", gavsResult), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                } catch (Exception e) {
                    log.error("Failed to write result to file {}", resultOutputFile, e);
                }
            }
            if (gavsResultFile != null && !gavsResultFile.isBlank()) {
                // write GAVs
                try {
                    Path resultPath = Paths.get(gavsResultFile);
                    String gavsResult = ReleaseSummary.gavs(result).replaceAll(",", "\n");
                    log.info("Writing to {} gavs:\n{}", resultPath, gavsResult);
                    Files.writeString(resultPath, gavsResult, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                } catch (Exception e) {
                    log.error("Failed to write GAVs to file {}", gavsResultFile, e);
                }
            }
            if (dependencyGraphFile != null && !dependencyGraphFile.isBlank()) {
                // write the dependency graph
                try {
                    Path resultPath = Paths.get(dependencyGraphFile);
                    String graph = ReleaseSummary.dependencyGraphDOT(result);
                    log.info("Writing to {} graph:\n{}", resultPath, graph);
                    Files.writeString(resultPath, graph, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                } catch (Exception e) {
                    log.error("Failed to write dependency graph to file {}", dependencyGraphFile, e);
                }
            }
            if (generateReleaseNotes) {
                try {
                    Path notesPath = Paths.get(releaseNotesFile);
                    if (notesPath.getParent() != null) {
                        Files.createDirectories(notesPath.getParent());
                    }
                    String notes = result.getReleaseNotes();
                    log.info("Writing release notes to {}", notesPath);
                    Files.writeString(notesPath, notes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                } catch (Exception e) {
                    log.error("Failed to write release notes to file {}", releaseNotesFile, e);
                }
            }
        } catch (Exception e) {
            if (summaryFile != null && !summaryFile.isBlank()) {
                // write summary
                try {
                    Path summaryPath = Paths.get(summaryFile);
                    String msg = String.format("Failed to perform maven bulk release: %s", e.getMessage());
                    log.info("Writing to {} summary:\n{}", summaryPath, msg);
                    Files.writeString(summaryPath, msg, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (Exception we) {
                    log.error("Failed to write summary to file {}", summaryFile, we);
                }
            }
            throw new IllegalStateException("Failed to perform maven bulk release", e);
        }
    }
}
