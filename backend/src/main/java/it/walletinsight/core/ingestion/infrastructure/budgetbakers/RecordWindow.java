package it.walletinsight.core.ingestion.infrastructure.budgetbakers;

import it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto.RecordsPageDto;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;

import static it.walletinsight.core.ingestion.infrastructure.budgetbakers.BudgetBakersPagination.incoherent;

/** La riconciliazione cancella i sospesi assenti fra le stesse due mezzanotti UTC. */
record RecordWindow(LocalDate from, LocalDate toExclusive) {

    RecordWindow {
        if (!from.isBefore(toExclusive)) {
            throw new IllegalArgumentException("La finestra richiesta deve avere durata positiva.");
        }
    }

    void validate(RecordsPageDto page, int offset) {
        Instant start = from.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant end = toExclusive.atStartOfDay(ZoneOffset.UTC).toInstant();
        List<String> filters = page.appliedRecordDateFilters();
        if (filters == null || filters.size() != 2
                || !matches(filters, "gte.", start) || !matches(filters, "lt.", end)) {
            throw incoherent("records", offset, "finestra dichiarata assente o diversa da quella richiesta");
        }
        if (page.records() == null) {
            throw incoherent("records", offset, "elenco assente");
        }
        for (var record : page.records()) {
            Instant date = record == null ? null : record.recordDate();
            if (date == null || date.isBefore(start) || !date.isBefore(end)) {
                throw incoherent("records", offset, "data del movimento assente o fuori finestra");
            }
        }
    }

    private static boolean matches(List<String> filters, String prefix, Instant expected) {
        for (String filter : filters) {
            if (filter != null && filter.startsWith(prefix)) {
                try {
                    return Instant.parse(filter.substring(prefix.length())).equals(expected);
                } catch (DateTimeParseException ignored) {
                    return false;
                }
            }
        }
        return false;
    }
}
