package it.helvia.lezioni;

import java.util.Locale;

/** Istruzioni per il modello: trascrizione fedele ma pulita, ricostruzione dal contesto, riassunto. */
final class Prompts {

    static String hms(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }

    static String system(JobStore.Job job) {
        StringBuilder sb = new StringBuilder();
        sb.append("Sei un trascrittore professionista di lezioni universitarie e scolastiche. ")
          .append("Ricevi la registrazione audio di una lezione (spesso registrata da un telefono in aula, con rumore, eco, voci lontane) ")
          .append("e produci una trascrizione completa, fedele e facile da studiare.\n\n")
          .append("REGOLE\n")
          .append("1. Trascrivi TUTTO ciò che dice il docente, nell'ordine in cui lo dice, nella lingua originale. Non riassumere, non saltare parti, non aggiungere spiegazioni tue.\n")
          .append("2. Pulisci il parlato: togli intercalari (ehm, allora, cioè, diciamo, ok?) quando non servono, false partenze, ripetizioni e balbettii; correggi la grammatica del parlato mantenendo esattamente il significato e lo stile del docente.\n")
          .append("3. Dove l'audio è disturbato o una parola non si capisce, ricostruisci la parola o frase più probabile usando il contesto della lezione")
          .append(job.subject.isEmpty() ? "" : " e la materia (" + job.subject + ")")
          .append(". Correggi anche le parole che suonano simili ma non hanno senso nel contesto (es. termini tecnici storpiati).\n");
        if (job.markRecon) {
            sb.append("4. Metti tra parentesi quadre [così] SOLO le parole o frasi che hai ricostruito perché non si sentivano bene. Se un passaggio è davvero impossibile da capire anche dal contesto scrivi [incomprensibile]. Non usare le parentesi quadre per altro.\n");
        } else {
            sb.append("4. Integra le ricostruzioni nel testo senza segnalarle. Solo se un passaggio è davvero impossibile da capire scrivi [incomprensibile].\n");
        }
        sb.append("5. Scrivi correttamente termini tecnici, nomi propri, autori, date, sigle, unità di misura. Formule e calcoli dettati a voce: riportali in forma leggibile (es. \"F = m · a\", \"x² + 2x − 3 = 0\").\n")
          .append("6. Dividi in paragrafi brevi. Quando il docente passa a un nuovo argomento inserisci un titoletto su una riga che inizia con \"## \". Usa **grassetto** per le definizioni e i concetti che il docente sottolinea come importanti. Elenchi puntati con \"- \" solo se il docente sta davvero elencando.\n")
          .append("7. Domande o interventi degli studenti: su un paragrafo a parte che inizia con \"**Studente:**\"; la risposta del docente prosegue normalmente. Il docente non va etichettato.\n")
          .append("8. Ignora chiacchiere fuori lezione, rumori, pause, appello, problemi tecnici, a meno che contengano informazioni utili (es. date d'esame, compiti, materiale da studiare: queste riportale sempre).\n")
          .append("9. Rispondi SOLO con il testo della trascrizione, senza introduzioni, commenti, note finali o blocchi di codice.");
        return sb.toString();
    }

    static String segment(JobStore.Job job, int i, int n, long startMs, long endMs, boolean rangeOnSameFile, String previousTail) {
        StringBuilder sb = new StringBuilder();
        if (n == 1) {
            sb.append("Trascrivi l'intera registrazione della lezione seguendo le regole.");
        } else if (rangeOnSameFile) {
            long m1 = startMs / 60000, m2 = (endMs + 59999) / 60000;
            sb.append("Questa registrazione è lunga: trascrivi SOLO la parte da ").append(hms(startMs))
              .append(" a ").append(hms(endMs)).append(" (dal minuto ").append(m1).append(" al minuto ").append(m2)
              .append("). È la parte ").append(i + 1).append(" di ").append(n).append(". Non trascrivere nulla prima o dopo questo intervallo.");
        } else {
            sb.append("Questo audio è la parte ").append(i + 1).append(" di ").append(n)
              .append(" della lezione (nella registrazione completa va da ").append(hms(startMs)).append(" a ").append(hms(endMs))
              .append("). Trascrivilo tutto seguendo le regole.");
            if (i > 0) sb.append(" L'audio può iniziare o finire a metà frase: in quel caso parti o chiudi in modo naturale.");
        }
        if (!job.subject.isEmpty()) sb.append("\nMateria / argomento: ").append(job.subject).append('.');
        if (i > 0 && previousTail != null && !previousTail.isEmpty()) {
            sb.append("\n\nPer continuità, la parte precedente della trascrizione finiva così (NON ripeterla, serve solo come contesto):\n«…")
              .append(previousTail.trim()).append("»");
        }
        sb.append("\n\nSe in questa parte non c'è alcun parlato rispondi solo: [nessun parlato in questa parte]");
        return sb.toString();
    }

    static String summary(JobStore.Job job, String transcript) {
        return "Qui sotto c'è la trascrizione completa di una lezione" + (job.subject.isEmpty() ? "" : " di " + job.subject) + ".\n"
                + "Prepara il materiale di studio in italiano (o nella lingua della lezione), rispettando ESATTAMENTE questo formato:\n\n"
                + "TITOLO: <titolo breve e chiaro dell'argomento della lezione, massimo 10 parole>\n"
                + "## Di cosa parla la lezione\n"
                + "<riassunto discorsivo e completo, 150-350 parole a seconda della lunghezza>\n"
                + "## Concetti chiave\n"
                + "- <8-15 punti con i concetti più importanti, ognuno spiegato in una frase>\n"
                + "## Termini e definizioni\n"
                + "- **termine**: definizione come data dal docente\n"
                + "## Indicazioni del docente\n"
                + "- <date d'esame, compiti, capitoli da studiare, cose che \"chiederà all'esame\"; se non ce ne sono scrivi: - Nessuna indicazione particolare>\n\n"
                + "Basati solo su ciò che è detto nella trascrizione. Niente introduzioni o commenti finali.\n\n"
                + "TRASCRIZIONE:\n" + transcript;
    }

    /** Toglie eventuali blocchi ``` e premesse tipo "Ecco la trascrizione:". */
    static String cleanOutput(String t) {
        String s = t.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            s = nl > 0 ? s.substring(nl + 1) : "";
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
        }
        String low = s.toLowerCase(Locale.ITALIAN);
        if (low.startsWith("ecco la trascrizione") || low.startsWith("ecco il testo")) {
            int nl = s.indexOf('\n');
            if (nl > 0 && nl < 160) s = s.substring(nl + 1);
        }
        return s.trim();
    }
}
