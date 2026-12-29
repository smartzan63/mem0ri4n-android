"""Bundle only the shared console graph, with phone controls and a fixed local origin."""
from pathlib import Path
import base64
import hashlib
import sys

console = Path("core/tools/console/template.html").read_text()
page = Path("graph.html").read_text()

def section(start, end):
    if console.count(start) != 1:
        raise ValueError(f"Console changed, check graph boundary {start!r}")
    a = console.index(start)
    return console[a:console.index(end, a)]

def replace_once(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f"Expected one graph anchor {old!r}")
    return text.replace(old, new)

# Retain the renderer, level navigation, layout, search and file details.
# The APK provides the shell, input gestures and read-only transport.
js = section("const CATCOLORS =", "// Scope selector.")
js += section("/* ---- graph ---- */", "/* theme: auto")
js += section("let frames=0, rafId=null;", 'canvas.addEventListener("pointerdown"')
js += section("/* levels */", "/* personal / team switch */")
js = replace_once(js, "H = 560;", "H = canvas.clientHeight;")
js = replace_once(js, '  view = {x:0, y:0, k:1}; autoFit = true;', '''  view = {x:0, y:0, k:1}; autoFit = true;
  window.scrollTo(0,0);
  $("#topn").disabled = L.kind !== "top";''')
js = replace_once(js, 'd.tags.slice(0, 12)', 'd.tags')
js = replace_once(js, '  busy = true; canvas.style.cursor', '  $("#gcount").textContent="Loading…"; busy = true; canvas.style.cursor')
js = replace_once(js, 'catch(e){ $("#detail").innerHTML', 'catch(e){ $("#gcount").textContent=e.message; $("#detail").innerHTML')
# On small screens an edge through a label can obscure individual letters.
js = replace_once(js, '    shape(b, r);\n    ctx.fillStyle = color;', """    shape(b, r);
    ctx.fillStyle = dark ? "#1a2029" : "#ffffff";
    ctx.fill();
    ctx.fillStyle = color;""")
js = replace_once(js, 'const avail = 2*r*view.k*0.78;', 'const avail = 2*r*view.k*0.87;')
js = replace_once(js, 'const reach = n.kind==="mem" ? Math.max(10/view.k, n.r+3/view.k) : bubbleR(n);',
                  'const reach = Math.max(15/view.k, R(n));')
page = replace_once(page,"/* console-css */",section("<style>","</style>").removeprefix("<style>"))
page = replace_once(page,"/* console-js */",js)
script = page.split("<script>")[1].split("</script>")[0]
digest = base64.b64encode(hashlib.sha256(script.encode()).digest()).decode()
Path(sys.argv[1]).write_text(replace_once(page,"SCRIPT_HASH",digest))
