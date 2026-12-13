import {readFile, writeFile} from 'node:fs/promises';
import {build} from 'esbuild';

// Keep nCAD's own modules directly reloadable. Only bundle npm dependencies.
const {metafile} = await build({
  entryPoints: {codemirror: 'dev/codemirror-entry.mjs', chart: 'chart.js/auto', three: 'dev/three-entry.mjs'},
  outdir: 'bases/cad-api/resources/ncad/cad_api/web/vendor',
  outExtension: {'.js': '.mjs'},
  bundle: true, minify: true, format: 'esm', metafile: true
});

// Ship the notices for the packages that contributed code to each bundle.
for (const [file, {inputs}] of Object.entries(metafile.outputs)) {
  const packages = new Set();
  for (const input of Object.keys(inputs)) {
    const dir = input.match(/^node_modules\/(?:@[^/]+\/)?[^/]+/)?.[0];
    if (dir) packages.add(dir);
  }
  const notices = [];
  for (const dir of [...packages].sort()) {
    const {name, version} = JSON.parse(await readFile(dir + '/package.json', 'utf8'));
    const license = await readFile(dir + '/LICENSE', 'utf8').catch(error => {
      if (error.code !== 'ENOENT') throw error;
      return readFile(dir + '/LICENSE.md', 'utf8');
    });
    notices.push(name + ' ' + version + '\n\n' + license.trim());
  }
  await writeFile(file.replace(/\.mjs$/, '-LICENSE.txt'), notices.join('\n\n') + '\n');
}
