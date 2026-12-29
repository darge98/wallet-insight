package it.walletinsight.core.ingestion.infrastructure.budgetbakers.dto;

import java.util.List;

/** Metadati dichiarati dalla sorgente, prima della verifica della lettura completa. */
public interface PageDto<T> {
    List<T> items();

    Integer limit();

    Integer offset();

    Integer nextOffset();

    Integer total();
}
