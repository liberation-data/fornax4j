// Generates text with a real model, in process and in an isolated worker JVM, and checks the two agree:
// a check that a platform's natives run a model end to end, not just load (run by windows.yml, and by linux-natives.yml
// through natives-smoke.sh, with -Dfornax.library.path). The model is ggml-org's tinyllamas stories15M (19 MB), so it
// takes seconds on any runner.
//   java --enable-native-access=ALL-UNNAMED -Dfornax.library.path=<dir> -cp <fornax-api.jar><sep><fornax-gpu-arbiter.jar><sep><fornax-core.jar><sep><fornax-llama.jar> \
//        .github/scripts/GenerateOnce.java <stories15M-q4_0.gguf> [gpuLayers: 0, the CPU, by default; -1 for every layer]
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Mode;
import org.fornax4j.llama.LlamaModel.Options;

public class GenerateOnce {
    public static void main(String[] args) {
        String gguf = args[0];
        int gpuLayers = args.length > 1 ? Integer.parseInt(args[1]) : 0;
        Options greedy = Options.DEFAULT.withTemperature(0).withMaxTokens(24);
        String prompt = "Once upon a time";

        LlamaModel.Result inProcess;
        try (var m = new LlamaModel(gguf, gpuLayers, 256)) {
            inProcess = m.complete(prompt, greedy, null);
        }
        System.out.println("in process: " + inProcess.generatedTokens() + " tokens: " + prompt + inProcess.text());
        check(inProcess.generatedTokens() > 0 && !inProcess.text().isBlank(), "the model generated nothing");

        LlamaModel.Result isolated;
        try (var m = LlamaModel.isolated(gguf, gpuLayers, 256, Mode.CHAT)) {
            isolated = m.complete(prompt, greedy, null);
        }
        System.out.println("isolated:   " + isolated.generatedTokens() + " tokens: " + prompt + isolated.text());
        check(isolated.text().equals(inProcess.text()), "greedy text differs between in-process and the isolated worker");
    }

    static void check(boolean ok, String failure) {
        if (!ok) { System.err.println("FAILED: " + failure); System.exit(1); }
    }
}
