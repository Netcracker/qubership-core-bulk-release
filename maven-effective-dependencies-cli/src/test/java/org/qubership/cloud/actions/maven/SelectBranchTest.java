package org.qubership.cloud.actions.maven;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.qubership.cloud.actions.maven.model.GitConfig;
import org.qubership.cloud.actions.maven.model.RepositoryConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SelectBranchTest {

    private static final String WITH_BRANCH = "https://github.com/test/with-branch";
    private static final String WITHOUT_BRANCH = "https://github.com/test/without-branch";

    @TempDir
    Path dir;
    private String userHome;

    @BeforeEach
    void isolateGitCredentials() {
        // GitService writes to ~/.git-credentials
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", dir.toString());
    }

    @AfterEach
    void restoreUserHome() {
        System.setProperty("user.home", userHome);
    }

    @Test
    void repositoriesWithoutTheBranchAreSkipped() {
        Set<RepositoryConfig> selected = service().selectBranch(
                repositories(WITH_BRANCH + "[branch=main,pomFolder=lib]", WITHOUT_BRANCH + "[branch=main]"), "lts/26.4");

        assertEquals(List.of(WITH_BRANCH + " lts/26.4 lib"), selected.stream()
                .map(r -> String.join(" ", r.getUrl(), r.getBranch(), r.getPomFolder())).toList());
    }

    @Test
    void aBranchThatNoRepositoryHasIsRejected() {
        Set<RepositoryConfig> repositories = repositories(WITHOUT_BRANCH + "[branch=main]");

        assertThrows(IllegalArgumentException.class, () -> service().selectBranch(repositories, "lts/26.4"));
    }

    @Test
    void onlyTheExactBranchNameIsFound() throws Exception {
        String url = createRepository("lts/26.4");
        GitService gitService = new GitService(gitConfig());

        assertEquals(List.of(true, false, false), List.of(
                gitService.hasBranch(url, "lts/26.4"),
                gitService.hasBranch(url, "26.4"),
                gitService.hasBranch(url, "lts/26")));
    }

    @Test
    void anUnreadableRepositoryIsAnErrorRatherThanAMissingBranch() {
        String url = dir.resolve("absent").toUri().toString();

        assertThrows(IllegalStateException.class, () -> new GitService(gitConfig()).hasBranch(url, "main"));
    }

    private static MavenEffectiveDependenciesService service() {
        return new MavenEffectiveDependenciesService(new GitService(gitConfig()) {
            @Override
            public boolean hasBranch(String url, String branch) {
                return url.equals(WITH_BRANCH) && branch.equals("lts/26.4");
            }
        });
    }

    private static GitConfig gitConfig() {
        return GitConfig.builder().url("https://github.com").username("test").password("test").build();
    }

    private static Set<RepositoryConfig> repositories(String... configs) {
        return List.of(configs).stream().map(RepositoryConfig::fromConfig)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private String createRepository(String branch) throws Exception {
        Path repository = Files.createDirectory(dir.resolve("repository"));
        try (Git git = Git.init().setDirectory(repository.toFile()).setInitialBranch(branch).call()) {
            git.commit().setMessage("init").setAuthor("test", "test@test.com").setCommitter("test", "test@test.com")
                    .setSign(false).call();
        }
        return repository.toUri().toString();
    }
}
