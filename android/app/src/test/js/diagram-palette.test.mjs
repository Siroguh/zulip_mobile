// Run with: node --test app/src/test/js/diagram-palette.test.mjs (from android/)
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {gunzipSync} from 'node:zlib';

const asset = name => readFileSync(new URL(`../../main/assets/${name}`, import.meta.url), 'utf8');
const worker = asset('diagram.html').split('id="worker">')[1].split('</script>')[0]
  .replace('/* BUNDLED_PELE */', () => asset('pele.global.js'));
const self = {};
const portableSvg = Function('self', worker + '\nreturn portableSvg;')(self);

async function render(source, dark = false) {
  let result;
  self.postMessage = data => { result = data; };
  await self.onmessage({data: {source, dark}});
  assert.ok(result.image && result.compressed);
  const preview = await result.image.text();
  const exported = gunzipSync(await result.compressed.arrayBuffer()).toString();
  assert.ok(preview === exported, 'Preview and exports must use the same SVG');
  return exported;
}

const xy = `xychart-beta
  x-axis [a, b, c]
  bar "Sales" [1,2,3]
  line "Forecast" [2,3,4]`;

test('XY bars, lines and legend use init colors; the next plain chart uses its own defaults', async () => {
  const init = '%%{init: {"themeVariables":{"xyChart":{"plotColorPalette":"#2474BF, #F63"}}}}%%';
  const custom = await render(`${init}\n${xy}`, true);
  assert.equal(custom.match(/fill="#2474BF"/g)?.length, 2);
  assert.equal(custom.match(/stroke="#F63"/g)?.length, 2);
  assert.match(custom, /class="pele-series pele-line"[^>]* fill="#F63"/);
  assert.match(custom, /<svg [^>]* fill="#eeeeee"/);
  assert.doesNotMatch(custom, /--pele-series-|#4c78a8|#f58518/);

  const plain = await render(xy);
  assert.equal(plain.match(/fill="#4c78a8"/g)?.length, 2);
  assert.equal(plain.match(/stroke="#f58518"/g)?.length, 2);
  assert.match(plain, /<svg [^>]* fill="#1f1f1f"/);
});

test('pie slices preserve literal variables in labels and data IDs and reject non-colors', async () => {
  const literal = 'var(--pele-series-1,#4c78a8)';
  const svg = await render(`%%{init: {"themeVariables":{"pie1":"#12345678","pie2":"var(--pele-bg,#111)"}}}%%
pie
  "${literal}" : 1
  "B" : 2`);
  assert.ok(svg.includes(`data-id="${literal}"`));
  assert.ok(svg.includes(`>${literal}</text>`));
  assert.equal(svg.match(/fill="#12345678"/g)?.length, 2);
  assert.equal(svg.match(/fill="#f58518"/g)?.length, 2);
  assert.doesNotMatch(svg, /#111|--pele-bg/);
});

test('only root style colors reach presentation attributes, including gradient stops', () => {
  const svg = portableSvg(`<svg style="--pele-series-1:url(#other);--pele-series-2:#12345;--pele-series-8:#abcd">
    <g data-id="--pele-series-8:#bad" fill="var(--pele-series-1,#abc)" stroke="var(--pele-series-2,#def)">
      <stop stop-color="var(--pele-series-8,#000)" style="color:var(--pele-series-8,#000)"/>
    </g></svg>`);
  assert.match(svg, /data-id="--pele-series-8:#bad" fill="#abc" stroke="#def"/);
  assert.match(svg, /stop-color="#abcd" style="color:#abcd"/);
  assert.doesNotMatch(svg, /url\(|#12345/);
});
