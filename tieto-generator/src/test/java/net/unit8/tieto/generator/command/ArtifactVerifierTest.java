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

    private SqlFunctionFile currentPlus(String name, String sql) {
        SqlFunctionFile file = fileWith("order_repository_find_by_id_v1",
                function("order_repository_find_by_id_v1", "") + "\n" + MARKER);
        file.putAll(List.of(new GeneratedFunction(name, sql, null)));
        return file;
    }

    @Test
    void aBlockOfAnotherRepositoryIsRefused() {
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo,
                currentPlus("customer_repository_find_all_v1", function("customer_repository_find_all_v1", ""))))
                .hasMessageContaining("customer_repository_find_all_v1 is not a function of OrderRepository");
    }

    @Test
    void aBlockMarkedByAnotherRepositoryIsRefused() {
        // OrderRepositoryItem's functions share the order_repository_ prefix; its marker tells them apart.
        String name = "order_repository_item_find_all_v1";
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo, currentPlus(name, function(name, "")
                + "\nCOMMENT ON FUNCTION " + name + " IS 'tieto:generated repository=OrderRepositoryItem method=findAll version=1';")))
                .hasMessageContaining("ownership marker of OrderRepositoryItem");
    }

    @Test
    void aHelperCalledButNotDefinedIsCaught() {
        String name = "order_repository_find_by_spec_v1";
        String body = "CREATE OR REPLACE FUNCTION " + name + "(p bigint) RETURNS jsonb LANGUAGE sql"
                + " AS $$ SELECT " + name + "_spec_to_sql(NULL::jsonb)::jsonb $$;";
        assertThatThrownBy(() -> ArtifactVerifier.checkStatically(repo, currentPlus(name, body)))
                .hasMessageContaining("calls " + name + "_spec_to_sql, which its block does not define");
    }

    @Test
    void aHelperMentionedOnlyInACommentOrALiteralIsNotACall() {
        String name = "order_repository_find_by_spec_v1";
        String body = "CREATE OR REPLACE FUNCTION " + name + "(p bigint) RETURNS jsonb LANGUAGE sql AS $$\n"
                + "  -- was: " + name + "_spec_to_sql(spec)\n"
                + "  SELECT to_jsonb('" + name + "_spec_to_sql(x)'::text) $$;";
        assertThatCode(() -> ArtifactVerifier.checkStatically(repo, currentPlus(name, body)))
                .doesNotThrowAnyException();
    }
}
