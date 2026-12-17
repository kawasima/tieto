package net.unit8.tieto.generator.command;

import net.unit8.tieto.generator.ai.GeneratedFunction;
import net.unit8.tieto.generator.output.SqlFunctionFile;
import net.unit8.tieto.generator.parser.GeneratorException;
import net.unit8.tieto.generator.parser.RepositoryParser;
import net.unit8.tieto.generator.parser.RepositorySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The static half of the structural checks, applied to the committed file — including hand edits. */
class ArtifactVerifierTest {

    @TempDir
    Path dir;

    private RepositorySpec repo;

    private static final String MARKER =
            "COMMENT ON FUNCTION order_repository_find_by_id_v1 IS 'tieto:generated repository=OrderRepository';";

    @BeforeEach
    void parse() throws IOException {
        repo = new RepositoryParser().parse(new CommandFixture(dir).sourceDir, "com.example.OrderRepository");
    }

    private SqlFunctionFile fileWith(String name, String sql) {
        SqlFunctionFile file = SqlFunctionFile.fresh("-- test");
        file.putAll(List.of(new GeneratedFunction(name, sql, null)));
        return file;
    }

    private static String function(String name, String extra) {
        return "CREATE OR REPLACE FUNCTION " + name + "(p bigint) RETURNS jsonb LANGUAGE sql " + extra
                + " AS $$ SELECT NULL::jsonb $$;";
    }

    @Test
    void aGeneratedBlockWithItsOwnershipCommentPasses() {
        assertThatCode(() -> ArtifactVerifier.checkStatically(repo,
                fileWith("order_repository_find_by_id_v1", function("order_repository_find_by_id_v1", "") + "\n" + MARKER)))
                .doesNotThrowAnyException();
    }

    @Test
    void securityDefinerAddedDuringReviewIsCaught() {
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo,
                fileWith("order_repository_find_by_id_v1",
                        function("order_repository_find_by_id_v1", "SECURITY DEFINER") + "\n" + MARKER)))
                .isInstanceOf(GeneratorException.class)
                .hasMessageContaining("SECURITY DEFINER");
    }

    @Test
    void aGrantAddedInsideABlockIsCaught() {
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo,
                fileWith("order_repository_find_by_id_v1", function("order_repository_find_by_id_v1", "")
                        + "\nGRANT EXECUTE ON FUNCTION order_repository_find_by_id_v1(bigint) TO app;")))
                .hasMessageContaining("non-CREATE-FUNCTION statement");
    }

    @Test
    void aCurrentMethodWithoutABlockIsCaught() {
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo,
                fileWith("order_repository_find_by_id_v0", function("order_repository_find_by_id_v0", ""))))
                .hasMessageContaining("no block for order_repository_find_by_id_v1");
    }

    @Test
    void aSupersededBlockIsCheckedToo() {
        SqlFunctionFile file = fileWith("order_repository_find_by_id_v1", function("order_repository_find_by_id_v1", ""));
        file.putAll(List.of(new GeneratedFunction("order_repository_find_by_id_v0",
                function("order_repository_find_by_id_v0", "SECURITY DEFINER"), null)));
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo, file))
                .hasMessageContaining("order_repository_find_by_id_v0");
    }

    @Test
    void anOwnershipCommentOnAnotherFunctionIsCaught() {
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo,
                fileWith("order_repository_find_by_id_v1", function("order_repository_find_by_id_v1", "")
                        + "\nCOMMENT ON FUNCTION pg_sleep IS 'tieto:generated';")))
                .hasMessageContaining("unexpected function 'pg_sleep'");
    }
}
