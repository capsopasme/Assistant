// The translation process (":translate", TranslateService). Hy-MT3 on llama.cpp, CPU only.
package io.github.capsopasme.assistant.translate;

import io.github.capsopasme.assistant.translate.ITranslatePartial;

interface ITranslateService {
    /** maps the model (again only when path or settings changed); null on success, else the reason */
    String load(String path, int threads, int nCtx);
    /**
     * Translates one text, blocking until done, cancelled or timed out. Result JSON:
     * {"status": "ok"|"cancelled"|"timeout"|"error"|"too_long", "text", "error", "prompt", "reused",
     *  "gen", "promptMs", "genMs", "eos", "loop"}. partial (optional) gets the text so far.
     */
    String translate(String text, String target, String source, String context, boolean greedy, int timeoutMs,
            ITranslatePartial partial);
    /** stops the running load or translation (it returns at once) */
    void cancel();
    /** frees the model; the process exits once nobody is bound */
    void release();
    /** model and engine settings, empty when nothing is loaded */
    String describe();
    /** this process, for the watchdog (a native call that never returns gets the process killed) */
    int pid();
}
