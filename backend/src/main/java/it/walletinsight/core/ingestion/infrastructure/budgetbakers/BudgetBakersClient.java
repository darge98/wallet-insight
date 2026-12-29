package it.walletinsight.core.ingestion.infrastructure.budgetbakers;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import it.walletinsight.core.ingestion.domain.RejectedCredentialsException;
import it.walletinsight.core.ingestion.domain.SourceUnavailableException;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.AccountDto;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.AccountsPageDto;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.CategoriesPageDto;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.CategoryDto;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.RecordDto;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.RecordsPageDto;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

/**
 * Le chiamate in lettura verso l'API Wallet: conti, categorie, movimenti.
 *
 * Il filtro `recordDate` è sempre esplicito, e non per scelta stilistica:
 * senza, l'API ne applica uno suo di tre mesi a ritroso e lo dichiara soltanto
 * in `appliedRecordDateFilters`. Un import scritto senza saperlo sembrerebbe
 * funzionare leggendo un periodo che non ha chiesto.
 *
 * La finestra si delimita da entrambi i lati: l'estremo superiore serve perché
 * i movimenti pianificati possono avere una data futura, e senza `lt`
 * finirebbero dentro il periodo richiesto.
 *
 * Il token è un parametro e non uno stato del client: ogni connessione ha il
 * suo, e lo stesso client serve tutti gli utenti.
 */
@Component
class BudgetBakersClient {

    /** Ogni movimento arriva anche in euro, al cambio del suo giorno: è la valuta dei totali. */
    private static final String CONVERT_TO = "EUR";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final BudgetBakersProperties properties;
    private final BudgetBakersPagination pagination;

    BudgetBakersClient(RestClient budgetBakersRestClient,
                       ObjectMapper budgetBakersObjectMapper,
                       BudgetBakersProperties properties) {
        this.restClient = budgetBakersRestClient;
        this.objectMapper = budgetBakersObjectMapper;
        this.properties = properties;
        this.pagination = new BudgetBakersPagination(properties.pageSize());
    }

    /**
     * Tutti i conti dell'utente, seguendo la paginazione.
     *
     * Gli archiviati sono compresi: il filtro `archived` viene omesso di
     * proposito, perche' un conto archiviato possiede comunque i movimenti
     * storici che l'API dei record continua a restituire. Escluderlo qui
     * lascerebbe quei movimenti senza un conto a cui appoggiarsi.
     *
     * `limit` e' sempre esplicito, come il filtro data sui record e per lo stesso
     * motivo: il valore predefinito e' basso (30 per specifica, 10 nella risposta
     * osservata) e un utente con piu' conti del limite ne perderebbe una parte
     * senza che nulla lo segnali.
     */
    List<AccountDto> accounts(String token) {
        return pagination.readAll("accounts", offset -> {
            String body = get(token, uri -> page(uri, "/v1/api/accounts", offset).build());
            return decode(body, AccountsPageDto.class, "accounts", offset);
        }, AccountDto::id);
    }

    List<CategoryDto> categories(String token) {
        return pagination.readAll("categories", offset -> {
            String body = get(token, uri -> page(uri, "/v1/api/categories", offset).build());
            return decode(body, CategoriesPageDto.class, "categories", offset);
        }, CategoryDto::id);
    }

    /** Una pagina di un elenco, sempre con `limit` esplicito e col totale. */
    private UriBuilder page(UriBuilder uriBuilder, String path, int offset) {
        return uriBuilder
                .path(path)
                .queryParam("limit", properties.pageSize())
                .queryParam("offset", offset)
                .queryParam("withTotal", true);
    }

    /**
     * Tutti i movimenti nella finestra indicata, seguendo la paginazione.
     *
     * `from` è incluso, `toExclusive` no: è la forma dei filtri `gte`/`lt`
     * dell'API, e tenerla anche qui evita di dover ricordare da che lato cade
     * l'estremo ogni volta che si legge il chiamante.
     */
    List<RecordDto> recordsBetween(String token, LocalDate from, LocalDate toExclusive) {
        var window = new RecordWindow(from, toExclusive);
        return pagination.readAll("records", offset -> recordsPage(token, window, offset), RecordDto::id);
    }

    private RecordsPageDto recordsPage(String token, RecordWindow window, int offset) {
        String body = get(token, uriBuilder -> page(uriBuilder, "/v1/api/records", offset)
                .queryParam("recordDate", "gte." + window.from())
                .queryParam("recordDate", "lt." + window.toExclusive())
                .queryParam("convertTo", CONVERT_TO)
                .build());
        var result = decode(body, RecordsPageDto.class, "records", offset);
        window.validate(result, offset);
        return result;
    }

    private <P> P decode(String body, Class<P> type, String endpoint, int offset) {
        if (body != null) {
            try {
                P result = objectMapper.readValue(body, type);
                if (result != null) {
                    return result;
                }
            } catch (JsonProcessingException ignored) {
                // Il messaggio di Jackson può contenere dati personali della risposta.
            }
        }
        throw BudgetBakersPagination.incoherent(endpoint, offset, "pagina assente o illeggibile");
    }

    /**
     * Gestiamo direttamente gli stati HTTP per tenere il corpo delle risposte di errore fuori dai log.
     * Rete giù e timeout escono come {@link ResourceAccessException}, il cui
     * messaggio porta l'URL con i filtri: diventano un errore che dice cosa è successo.
     */
    private String get(String token, Function<UriBuilder, URI> uri) {
        try {
            return restClient.get()
                    .uri(uri)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() == HttpStatus.UNAUTHORIZED.value()) {
                            throw new RejectedCredentialsException(
                                    "BudgetBakers ha rifiutato il token: va sostituito con uno nuovo.");
                        }
                        if (response.getStatusCode().value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
                            throw troppeRichieste(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
                        }
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            // Il dettaglio non cita il token: finisce nei log come tutto il resto.
                            var dettaglio = new IllegalStateException("BudgetBakers ha risposto %s"
                                    .formatted(response.getStatusCode()));
                            if (response.getStatusCode().is5xxServerError()) {
                                throw new SourceUnavailableException(
                                        "BudgetBakers ha un problema in questo momento: riprova più tardi.",
                                        dettaglio);
                            }
                            throw dettaglio;
                        }
                        return response.bodyTo(String.class);
                    });
        } catch (ResourceAccessException e) {
            throw new SourceUnavailableException(
                    "BudgetBakers non è raggiungibile o non ha risposto in tempo.", e);
        }
    }

    /**
     * Il limite di BudgetBakers è di 300 richieste l'ora per token, condiviso con l'MCP:
     * un 429 non è un errore da ritentare subito ma un invito a rallentare, e chi insiste
     * rischia la revoca del token. Nessun nuovo tentativo qui: ci pensa il giro dopo.
     */
    static SourceUnavailableException troppeRichieste(String retryAfter) {
        String attesa = minutiDiAttesa(retryAfter)
                .map("riprova fra %d minuti."::formatted)
                .orElse("riprova più tardi.");
        return new SourceUnavailableException(
                "BudgetBakers ha ricevuto troppe richieste da questo token: " + attesa,
                new IllegalStateException("BudgetBakers ha risposto 429, Retry-After: " + retryAfter));
    }

    /** `Retry-After` in secondi; la forma con la data HTTP non l'abbiamo mai vista, e ricade sul generico. */
    private static Optional<Long> minutiDiAttesa(String retryAfter) {
        try {
            long secondi = Long.parseLong(retryAfter.trim());
            return Optional.of(Math.max(1, (secondi + 59) / 60));
        } catch (NumberFormatException | NullPointerException _) {
            return Optional.empty();
        }
    }
}
