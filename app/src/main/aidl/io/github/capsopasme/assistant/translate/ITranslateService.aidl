// The translation process (":translate", TranslateService). Hy-MT3 on llama.cpp, CPU only.
package io.github.capsopasme.assistant.translate;

import io.github.capsopasme.assistant.translate.ITranslatePartial;

interface ITranslateService {
    /** maps the model (again only when path or settings changed); null on success, else the reason */
    String load(String path, int threads, int nCtx);
    /**
     * Translates one text, blocking until done, cancelled or timed out. id: the client's request id
     * (> 0, see cancel). Result JSON:
     * {"status": "ok"|"cancelled"|"timeout"|"error"|"too_long", "text", "error", "prompt", "reused",
     *  "gen", "promptMs", "genMs", "eos", "loop"}. partial (optional) gets the text so far.
     */
    String translate(long id, String text, String target, String source, String context, boolean greedy,
            int timeoutMs, ITranslatePartial partial);
    /**
     * Stops request id: the running one returns "cancelled" at once, one that has not reached the
     * engine yet returns "cancelled" without running. A load in progress goes on (the next request
     * needs the model). Never blocks the caller.
     */
    oneway void cancel(long id);
    /** stops everything and frees the model; never blocks the caller (the process exits once unbound) */
    oneway void release();
    /** model and engine settings, empty when nothing is loaded */
    String describe();
    /** this process, for the watchdog (a native call that never returns gets the process killed) */
    int pid();
}
