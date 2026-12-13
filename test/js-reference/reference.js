// Runs the JS libraries the Clojure ports replace, so tests can compare outputs.
// Reads one JSON request per line on stdin: {"fn": "readability" | "juice", "input": {...}}.
// Writes one JSON response per line on stdout.
// readability and juice (without options) match the cloud functions yakread used to call
// (cloud-fns/packages/yakread/*/main.js, now removed).
const readline = require('readline');
const { Readability } = require('@mozilla/readability');
const { JSDOM } = require('jsdom');
const juice = require('juice');

const fns = {
  readability({ html, url, options }) {
    const doc = new JSDOM(html, { url });
    return new Readability(doc.window.document, options).parse();
  },
  // Without options, this is what the juice cloud function did.
  juice({ html, options }) {
    try {
      return { html: juice(html, options || { webResources: { images: false, scripts: false, svgs: false } }) };
    } catch (e) {
      return { html: null, error: e.message };
    }
  },
  juiceInlineContent({ html, css, options }) {
    return { html: juice.inlineContent(html, css, options) };
  },
};

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  let out;
  try {
    const { fn, input } = JSON.parse(line);
    out = { result: fns[fn](input) };
  } catch (e) {
    out = { exception: String(e && e.stack || e) };
  }
  process.stdout.write(JSON.stringify(out) + '\n');
});
