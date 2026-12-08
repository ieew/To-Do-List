import io, re, sys
files = sys.argv[1:]
for f in files:
    s = io.open(f, encoding="utf-8").read()
    print(f, "total_lines=", s.count(chr(10)))
    print("  <div:", len(re.findall(r"<div[\s>]", s)), " </div>:", s.count("</div>"))
    for t in ["{#if", "{#each", "{:else if", "{:else}", "{/if}", "{/each}"]:
        print("  ", t, s.count(t))
    print("  <script>:", s.count("<script"), " </script>:", s.count("</script>"))
    print("  <style>:", s.count("<style>"), " </style>:", s.count("</style>"))
