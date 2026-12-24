#!/usr/bin/env python3
"""
A tiny, deterministic, random-weights llama model in GGUF, for tests only (never shipped to users).
Byte-level vocabulary (any text tokenises), ChatML specials and template. Its output is meaningless; what the
tests check is the pipeline: loading, the chat template, grammar-constrained sampling (schema-valid JSON even
from random weights), limits and timeouts.

    pip install gguf numpy
    python3 tools/model-ref/make_tiny_gguf.py app/dj-model/src/test/resources/tiny-llama.gguf
"""
import sys
import numpy as np
import gguf

def main(out):
    rng = np.random.default_rng(20261224)
    n_embd, n_head, n_ff, n_layer, n_ctx = 64, 4, 128, 2, 2048
    tokens, scores, types = [], [], []
    def add(t, ty, s=0.0): tokens.append(t.encode("utf-8")); types.append(ty); scores.append(s)
    T = gguf.TokenType
    add("<unk>", T.UNKNOWN); add("<s>", T.CONTROL); add("</s>", T.CONTROL)
    add("<|im_start|>", T.CONTROL); add("<|im_end|>", T.CONTROL)
    for b in range(256): add(f"<0x{b:02X}>", T.BYTE)
    n_vocab = len(tokens)

    w = gguf.GGUFWriter(out, "llama")
    w.add_name("fidelis-tiny-test")
    w.add_context_length(n_ctx); w.add_embedding_length(n_embd); w.add_block_count(n_layer)
    w.add_feed_forward_length(n_ff); w.add_head_count(n_head); w.add_head_count_kv(n_head)
    w.add_layer_norm_rms_eps(1e-5); w.add_rope_dimension_count(n_embd // n_head); w.add_vocab_size(n_vocab)
    w.add_tokenizer_model("llama")
    w.add_token_list(tokens); w.add_token_scores(scores); w.add_token_types(types)
    w.add_bos_token_id(1); w.add_eos_token_id(4); w.add_unk_token_id(0)
    w.add_add_bos_token(False)
    w.add_chat_template("{% for m in messages %}<|im_start|>{{ m['role'] }}\n{{ m['content'] }}<|im_end|>\n{% endfor %}{% if add_generation_prompt %}<|im_start|>assistant\n{% endif %}")
    f = lambda *s: (rng.standard_normal(s) * 0.02).astype(np.float32)
    w.add_tensor("token_embd.weight", f(n_vocab, n_embd))
    w.add_tensor("output_norm.weight", np.ones(n_embd, dtype=np.float32))
    w.add_tensor("output.weight", f(n_vocab, n_embd))
    for i in range(n_layer):
        p = f"blk.{i}."
        w.add_tensor(p + "attn_norm.weight", np.ones(n_embd, dtype=np.float32))
        for t in ("attn_q", "attn_k", "attn_v", "attn_output"): w.add_tensor(p + t + ".weight", f(n_embd, n_embd))
        w.add_tensor(p + "ffn_norm.weight", np.ones(n_embd, dtype=np.float32))
        w.add_tensor(p + "ffn_gate.weight", f(n_ff, n_embd)); w.add_tensor(p + "ffn_up.weight", f(n_ff, n_embd))
        w.add_tensor(p + "ffn_down.weight", f(n_embd, n_ff))
    w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
    print("wrote", out, n_vocab, "tokens")

if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "tiny-llama.gguf")
