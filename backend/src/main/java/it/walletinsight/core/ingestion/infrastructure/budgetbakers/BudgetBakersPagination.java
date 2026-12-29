package it.walletinsight.core.ingestion.infrastructure.budgetbakers;

import it.walletinsight.core.ingestion.domain.SourceUnavailableException;
import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.PageDto;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;

/** Una lettura incompleta non deve mai arrivare alla riconciliazione. */
final class BudgetBakersPagination {
    private final int requestedLimit;

    BudgetBakersPagination(int requestedLimit) {
        this.requestedLimit = requestedLimit;
    }

    <T> List<T> readAll(String endpoint, IntFunction<? extends PageDto<T>> fetch, Function<T, String> id) {
        List<T> all = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Integer total = null;
        while (true) {
            int offset = all.size();
            PageDto<T> page = fetch.apply(offset);
            validate(endpoint, offset, page);
            if (total != null && !total.equals(page.total())) {
                throw incoherent(endpoint, offset, "totale cambiato durante la lettura");
            }
            total = page.total();
            for (T item : page.items()) {
                String key = item == null ? null : id.apply(item);
                if (key == null || key.isBlank() || !seen.add(key)) {
                    throw incoherent(endpoint, offset, "identificativo assente o duplicato");
                }
                all.add(item);
            }
            if (page.nextOffset() == null) {
                return all;
            }
        }
    }

    private void validate(String endpoint, int offset, PageDto<?> page) {
        if (page.items() == null || page.offset() == null || page.offset() != offset) {
            throw incoherent(endpoint, offset, "elenco assente o offset inatteso");
        }
        // Per i conti la sorgente può ridurre a 20 il limite di 200 richiesto.
        if (page.limit() == null || page.limit() <= 0 || page.limit() > requestedLimit
                || page.items().size() > page.limit()) {
            throw incoherent(endpoint, offset, "limite di pagina incoerente");
        }
        long end = (long) offset + page.items().size();
        if (page.total() == null || end > page.total()) {
            throw incoherent(endpoint, offset, "totale assente o insufficiente");
        }
        if (end == page.total()) {
            if (page.nextOffset() != null) {
                throw incoherent(endpoint, offset, "nextOffset oltre la fine");
            }
        } else if (end == offset || page.nextOffset() == null || page.nextOffset() != end) {
            throw incoherent(endpoint, offset, "nextOffset assente o non contiguo");
        }
    }

    static SourceUnavailableException incoherent(String endpoint, int offset, String reason) {
        return new SourceUnavailableException(
                "BudgetBakers ha restituito dati incompleti o incoerenti. "
                        + "L'importazione è stata interrotta. Riprova più tardi.",
                new IllegalStateException("%s, offset %d: %s".formatted(endpoint, offset, reason)));
    }
}
