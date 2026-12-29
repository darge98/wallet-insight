# Wallet Insights

## Importazione dei movimenti

**Finestra richiesta**

Intervallo di tempo per cui Wallet Insights chiede i movimenti alla sorgente. Per BudgetBakers va dalla mezzanotte UTC del primo giorno incluso alla mezzanotte UTC del primo giorno escluso.

**Finestra dichiarata**

Intervallo che la sorgente indica di aver applicato a una pagina di movimenti. Può differire dalla **finestra richiesta**.

**Movimento in sospeso**

Movimento che la sorgente non ha ancora confermato. Alla conferma, BudgetBakers può sostituirlo con un nuovo movimento con un identificativo diverso.

**Segnaposto di importazione**

Giorno UTC del movimento più recente acquisito, usato per stabilire da quando rileggere i movimenti. Una lettura vuota non lo fa avanzare.
