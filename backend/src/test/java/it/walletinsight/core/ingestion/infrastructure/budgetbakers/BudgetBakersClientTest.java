package it.walletinsight.core.ingestion.infrastructure.budgetbakers;

import it.walletinsight.core.ingestion.domain.RejectedCredentialsException;
import it.walletinsight.core.ingestion.domain.SourceUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class BudgetBakersClientTest {

    private static final String TOKEN = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJtYXJ0YSJ9.aBcD1234";

    private static final LocalDate DAL = LocalDate.of(2026, 9, 1);
    private static final LocalDate AL_ESCLUSO = LocalDate.of(2026, 10, 1);

    private final RestClient.Builder builder = RestClient.builder().baseUrl("https://bb.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final BudgetBakersClient client = new BudgetBakersClient(
            builder.build(), new BudgetBakersHttpConfiguration().budgetBakersObjectMapper(),
            new BudgetBakersProperties("https://bb.test", 200));

    @Test
    void un401DiventaCredenzialiRifiutate() {
        server.expect(request -> { }).andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("Unauthorized"));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(RejectedCredentialsException.class);
    }

    @Test
    void unErroreDellaSorgenteLaRendeNonDisponibile() {
        server.expect(request -> { }).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class);
    }

    @Test
    void un429DiceQuantoAspettare() {
        server.expect(request -> { }).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, "600"));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .hasMessage("BudgetBakers ha ricevuto troppe richieste da questo token: riprova fra 10 minuti.");
    }

    @Test
    void un429SenzaRetryAfterLeggibileRestaGenerico() {
        server.expect(request -> { }).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .hasMessage("BudgetBakers ha ricevuto troppe richieste da questo token: riprova più tardi.");
    }

    @Test
    void unaRichiestaRifiutataPerAltroRestaUnErroreGenerico() {
        server.expect(request -> { }).andRespond(withStatus(HttpStatus.BAD_REQUEST));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(RejectedCredentialsException.class);
    }

    @Test
    void unTimeoutDiventaUnErroreLeggibile() {
        server.expect(request -> { }).andRespond(withException(new SocketTimeoutException("Read timed out")));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .hasMessage("BudgetBakers non è raggiungibile o non ha risposto in tempo.");
    }

    @Test
    void ilCorpoDiUnaRispostaDErroreNonFinisceNeiLog() {
        server.expect(request -> { }).andRespond(withStatus(HttpStatus.BAD_GATEWAY).body("x".repeat(2_000)));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .hasMessageNotContaining("xxx")
                .cause().hasMessageContaining("502").hasMessageNotContaining("xxx");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "gte.2026-09-01T00:00:00Z,lt.2026-09-25T00:00:00Z",
            "gte.2026-09-01T00:00:01Z,lt.2026-10-01T00:00:00Z",
            "gte.2026-08-31T22:00:00Z,lt.2026-10-01T00:00:00Z",
            "gte.2026-09-01T00:00:00Z,lt.2026-10-02T00:00:00Z",
            "gte.2026-09-01T00:00:00Z,gte.2026-09-01T00:00:00Z",
            "gte.illeggibile,lt.2026-10-01T00:00:00Z",
            "gte.2026-09-01T00:00:00Z", "null", "[]", "assenti"
    })
    void ancheUnaPaginaVuotaRichiedeLaFinestraEsatta(String filtri) {
        String campo = switch (filtri) {
            case "assenti" -> "";
            case "null", "[]" -> ",\"appliedRecordDateFilters\":" + filtri;
            default -> ",\"appliedRecordDateFilters\":[\"" + filtri.replace(",", "\",\"") + "\"]";
        };
        server.expect(queryParam("offset", "0")).andRespond(json("""
                {"records":[],"limit":200,"offset":0,"total":0%s}
                """.formatted(campo)));

        assertThatThrownBy(() -> client.recordsBetween(TOKEN, DAL, AL_ESCLUSO))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("records").hasMessageContaining("offset 0");
    }

    @Test
    void iContiSiLeggonoSeguendoLaPaginazione() {
        server.expect(queryParam("offset", "0"))
                .andRespond(json("""
                        {"accounts": [{"id": "acc-1"}], "limit": 1, "offset": 0, "nextOffset": 1, "total": 2}"""));
        server.expect(queryParam("offset", "1"))
                .andRespond(json("""
                        {"accounts": [{"id": "acc-2"}], "limit": 1, "offset": 1, "total": 2}"""));

        assertThat(client.accounts(TOKEN)).extracting("id").containsExactly("acc-1", "acc-2");
        server.verify();
    }

    @Test
    void unaPaginazioneCheNonAvanzaSiFerma() {
        // Senza il controllo il ciclo chiederebbe la stessa pagina all'infinito.
        server.expect(queryParam("offset", "0"))
                .andRespond(json("""
                        {"accounts": [{"id": "acc-1"}], "limit": 200, "offset": 0, "nextOffset": 0, "total": 2}"""));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("nextOffset");
    }

    @Test
    void leCategorieChiedonoUnaPaginaConLimitEsplicito() {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith("https://bb.test/v1/api/categories")))
                .andExpect(queryParam("limit", "200"))
                .andExpect(queryParam("withTotal", "true"))
                .andRespond(json("""
                        {"categories": [{"id": "cat-1", "name": "Ristoranti"}], "limit": 200, "offset": 0, "total": 1}"""));

        assertThat(client.categories(TOKEN)).extracting("name").containsExactly("Ristoranti");
    }

    @Test
    void leCategorieSenzaIlCampoAttesoFannoFallireLaLettura() {
        server.expect(queryParam("offset", "0")).andRespond(json("""
                {"limit": 200, "offset": 0}"""));

        assertThatThrownBy(() -> client.categories(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("categories");
    }

    @Test
    void iMovimentiChiedonoLaFinestraConEntrambiGliEstremi() {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith("https://bb.test/v1/api/records")))
                .andExpect(queryParam("recordDate", "gte.2026-09-01", "lt.2026-10-01"))
                .andExpect(queryParam("offset", "0"))
                .andRespond(json("""
                        {"records": [], "limit": 200, "offset": 0, "total": 0,
                         "appliedRecordDateFilters":["lt.2026-10-01T00:00:00Z","gte.2026-09-01T02:00:00+02:00"]}"""));

        assertThat(client.recordsBetween(TOKEN, DAL, AL_ESCLUSO)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-08-31T23:59:59Z", "2026-10-01T00:00:00Z", "null"})
    void laSecondaPaginaNonPuoContenereMovimentiFuoriFinestraOSenzaData(String data) {
        paginaMovimenti(0, "\"2026-09-01T00:00:00Z\"");
        paginaMovimenti(1, data.equals("null") ? "null" : "\"" + data + "\"");

        assertThatThrownBy(() -> client.recordsBetween(TOKEN, DAL, AL_ESCLUSO))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("offset 1");
        server.verify();
    }

    @Test
    void includeIlPrimoIstanteEdEscludeLaMezzanotteSuccessiva() {
        paginaMovimenti(0, "\"2026-09-01T00:00:00Z\"");
        paginaMovimenti(1, "\"2026-09-30T23:59:59.999Z\"");

        assertThat(client.recordsBetween(TOKEN, DAL, AL_ESCLUSO)).extracting("id").containsExactly("r0", "r1");
    }

    private void paginaMovimenti(int offset, String data) {
        server.expect(queryParam("offset", Integer.toString(offset))).andRespond(json("""
                {"records":[{"id":"r%d","recordDate":%s}],"limit":1,"offset":%d,"total":2,%s
                 "appliedRecordDateFilters":["gte.2026-09-01T00:00:00Z","lt.2026-10-01T00:00:00Z"]}
                """.formatted(offset, data, offset, offset == 0 ? "\"nextOffset\":1," : "")));
    }

    @Test
    void accettaIlLimiteRidottoDallaSorgentePerIConti() {
        server.expect(queryParam("limit", "200")).andRespond(json("""
                {"accounts":[{"id":"a"}],"limit":20,"offset":0,"total":1}
                """));
        assertThat(client.accounts(TOKEN)).extracting("id").containsExactly("a");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"offset\":0,\"limit\":20",
            "\"offset\":0,\"limit\":20,\"total\":-1",
            "\"offset\":0,\"limit\":20,\"total\":0",
            "\"offset\":0,\"limit\":20,\"total\":2",
            "\"offset\":0,\"limit\":20,\"total\":1,\"nextOffset\":1",
            "\"offset\":0,\"limit\":20,\"total\":3,\"nextOffset\":2",
            "\"offset\":1,\"limit\":20,\"total\":1",
            "\"limit\":20,\"total\":1",
            "\"offset\":0,\"total\":1",
            "\"offset\":0,\"limit\":0,\"total\":1",
            "\"offset\":0,\"limit\":201,\"total\":1"
    })
    void metadatiIncoerentiInterromponoLaLetturaSenzaAltreRichieste(String metadati) {
        server.expect(queryParam("offset", "0")).andRespond(json("""
                {"accounts":[{"id":"a"}],%s}
                """.formatted(metadati)));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("accounts").hasMessageContaining("offset 0");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            2 | {}
            2 | {"id":" "}
            2 | null
            2 | {"id":"a"}
            3 | {"id":"b"},{"id":"b"}
            """)
    void ogniCategoriaDeveAvereUnIdentificativoUnicoNellaLettura(int totale, String elementi) {
        server.expect(queryParam("offset", "0")).andRespond(json("""
                {"categories":[{"id":"a"}],"limit":1,"offset":0,"total":%d,"nextOffset":1}
                """.formatted(totale)));
        server.expect(queryParam("offset", "1")).andRespond(json("""
                {"categories":[%s],"limit":2,"offset":1,"total":%d}
                """.formatted(elementi, totale)));

        assertThatThrownBy(() -> client.categories(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("offset 1").hasMessageContaining("identificativo");
        server.verify();
    }

    @Test
    void ilTotaleNonPuoCambiareAncheSeLultimaPaginaSembraCompleta() {
        server.expect(queryParam("offset", "0")).andRespond(json("""
                {"accounts":[{"id":"a"}],"limit":1,"offset":0,"total":3,"nextOffset":1}
                """));
        server.expect(queryParam("offset", "1")).andRespond(json("""
                {"accounts":[{"id":"b"}],"limit":1,"offset":1,"total":2}
                """));

        assertThatThrownBy(() -> client.accounts(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("totale");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "", "{\"categories\":\"dato-riservato\"}", "{\"dato-riservato\""})
    void unaPaginaIlleggibileNonEsponeIlContenutoDellaRisposta(String corpo) {
        server.expect(queryParam("offset", "0")).andRespond(json(corpo));

        assertThatThrownBy(() -> client.categories(TOKEN))
                .isInstanceOf(SourceUnavailableException.class)
                .hasMessage("BudgetBakers ha restituito dati incompleti o incoerenti. "
                        + "L'importazione è stata interrotta. Riprova più tardi.")
                .cause().hasMessageContaining("categories, offset 0").hasMessageNotContaining("dato-riservato").hasNoCause();
    }

    @Test
    void unaFinestraDiversaSullaSecondaPaginaInvalidaAncheLaPrima() {
        paginaMovimenti(0, "\"2026-09-01T00:00:00Z\"");
        server.expect(queryParam("offset", "1")).andRespond(json("""
                {"records":[{"id":"r1","recordDate":"2026-09-10T00:00:00Z"}],"limit":1,"offset":1,"total":2,
                 "appliedRecordDateFilters":["gte.2026-09-01T00:00:00Z","lt.2026-09-25T00:00:00Z"]}
                """));

        assertThatThrownBy(() -> client.recordsBetween(TOKEN, DAL, AL_ESCLUSO))
                .isInstanceOf(SourceUnavailableException.class)
                .cause().hasMessageContaining("offset 1").hasMessageContaining("finestra");
        server.verify();
    }

    @Test
    void unaFinestraSenzaDurataEUnErroreDelChiamante() {
        assertThatThrownBy(() -> client.recordsBetween(TOKEN, DAL, DAL))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"accounts\":[],\"limit\":20,\"offset\":0,\"total\":2,\"nextOffset\":1}",
            "{\"accounts\":[{\"id\":\"a\"},{\"id\":\"b\"}],\"limit\":1,\"offset\":0,\"total\":2}"
    })
    void unaPaginaNonPuoSaltareElementiOSuperareIlLimite(String corpo) {
        server.expect(queryParam("offset", "0")).andRespond(json(corpo));
        assertThatThrownBy(() -> client.accounts(TOKEN)).isInstanceOf(SourceUnavailableException.class);
    }

    private static org.springframework.test.web.client.ResponseCreator json(String body) {
        return withSuccess(body, MediaType.APPLICATION_JSON);
    }
}
