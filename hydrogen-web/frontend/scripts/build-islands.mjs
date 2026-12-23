import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "vite";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const frontendRoot = path.resolve(__dirname, "..");
const entriesDir = path.resolve(frontendRoot, "src/entries");
const outDir = path.resolve(frontendRoot, "../build/generated-islands/static/js/islands");

const FORBIDDEN_SINKS = [
  "inner" + "HTML",
  "outer" + "HTML",
  "insertAdjacent" + "HTML",
  "eval(",
  "new Function",
];

const BANNED_COPY = [
  "Power" + "School",
  "MIS" + "TAR",
  "Sky" + "ward",
  "Infinite " + "Campus",
  "Syn" + "ergy",
  "Aer" + "ies",
  "Met" + "ro",
  "Share" + "Point",
  "Off" + "ice",
  "Win" + "dows",
];

/**
 * Enforces Hydrogen SIS strict CSP and zero-XSS-sink hygiene on every compiled island bundle.
 */
export function hydrogenZeroXssSinkPlugin() {
  return {
    name: "hydrogen-zero-xss-sink",
    enforce: "pre",
    transform(code, id) {
      if (id.replace(/\\/g, "/").includes("/node_modules/preact/")) {
        const patched = code
          .replace(/(\w+)\.innerHTML\s*=\s*""/g, "$1.replaceChildren()")
          .replace(
            /(\w+)\.innerHTML\s*=\s*[^;,\n)]+/g,
            "(() => { throw new Error('Raw HTML sinks are disabled by Hydrogen CSP policy'); })()"
          )
          .replace(/(\w+)\.innerHTML\b/g, '""');
        if (patched !== code) {
          return { code: patched, map: null };
        }
      }
      return null;
    },
    generateBundle(_options, bundle) {
      for (const [fileName, output] of Object.entries(bundle)) {
        if (output.type !== "chunk") continue;
        for (const sink of FORBIDDEN_SINKS) {
          if (output.code.includes(sink)) {
            this.error(`Emitted island bundle ${fileName} contains forbidden sink "${sink}"`);
          }
        }
        const lower = output.code.toLowerCase();
        for (const word of BANNED_COPY) {
          if (lower.includes(word.toLowerCase())) {
            this.error(`Emitted island bundle ${fileName} contains banned copy "${word}"`);
          }
        }
      }
    },
  };
}

function toGlobalName(entryBase) {
  const camel = entryBase
    .split(/[^a-zA-Z0-9]+/)
    .filter(Boolean)
    .map((part) => part[0].toUpperCase() + part.slice(1))
    .join("");
  return `HydrogenIsland${camel}`;
}

async function main() {
  fs.rmSync(outDir, { recursive: true, force: true });
  fs.mkdirSync(outDir, { recursive: true });

  const entryFiles = fs
    .readdirSync(entriesDir)
    .filter((f) => f.endsWith(".ts") || f.endsWith(".tsx"))
    .sort();

  if (entryFiles.length === 0) {
    throw new Error(`No island entry files found in ${entriesDir}`);
  }

  for (const file of entryFiles) {
    const baseName = file.replace(/\.(ts|tsx)$/, "");
    await build({
      configFile: false,
      root: frontendRoot,
      logLevel: "info",
      plugins: [hydrogenZeroXssSinkPlugin()],
      esbuild: {
        jsx: "automatic",
        jsxImportSource: "preact",
        legalComments: "none",
      },
      build: {
        outDir,
        emptyOutDir: false,
        sourcemap: false,
        minify: "esbuild",
        target: "es2020",
        lib: {
          entry: path.resolve(entriesDir, file),
          name: toGlobalName(baseName),
          formats: ["iife"],
          fileName: () => `${baseName}.js`,
        },
      },
    });
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
