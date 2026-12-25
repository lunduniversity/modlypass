# loadtest: several coding agents at once

Runs N OpenCode sessions at the same time against a modlypass gateway and measures what each request
experiences: time to first token, tokens per second, prompt size, failures. Numbers only; the
gateway and this tool's table never hold prompts or code (the sessions' own folders do).

Needs a Linux machine with rootless Podman, Java 21 and the OpenCode binary
(`~/.opencode/bin/opencode`). Build one jar and copy it there:

```
scala --power package loadtest --assembly --preamble=false -f -o loadtest.jar
java -jar loadtest.jar dry-run --out dry1 --levels 1,3 --minutes 0.5      # fake model, no key, no GPU
java -jar loadtest.jar run --gateway https://<host>/modlypass --key-file ~/.config/modlypass/research-key \
  --model Qwen4-35B-A3B-FP8 --out run1 --levels 1,2,4,8 --minutes 10 --long-level 8
```

Run it in tmux: a run takes levels x minutes. Results: `requests.tsv` (one line per request) and
`report.md` in `--out`, and per session OpenCode's own output and the code it wrote.

- **Sandbox:** by default OpenCode runs commands and writes files without asking, so each session runs in
  its own container: no network, no capabilities, read-only root, limits on memory, CPU and
  processes, and from the host only its own folder. Its only way out is a Unix socket to a proxy in
  this tool.
- **The API key** is read by the proxy from a file only you can read (mode 600). The containers and
  the results never hold it.
- **The proxy** also sets thinking on or off and asks for token counts, so agents need no special
  settings.
- **Stages:** `--levels` gives sessions at once, one stage each. `--long-level N` adds a stage where a
  very long prompt arrives halfway: how much do the others wait?
- **Reading the table:** requests cut because a stage ended are counted apart from failures. The
  sessions never pause to read or think, so N sessions load the model more than N students do.
