// Trim equal edges before comparing. Bound the matrix so large handler files stay usable.
export function diffLines(before, after) {
  const lines = text => text ? text.match(/[^\n]*\n|[^\n]+$/g) : [];
  const left = lines(before), right = lines(after), chunks = [];
  const append = (kind, text) => {
    if (!text) return;
    if (chunks.at(-1)?.kind === kind) chunks.at(-1).text += text;
    else chunks.push({kind, text});
  };
  let start = 0, l = left.length, r = right.length;
  while (start < l && start < r && left[start] === right[start]) start++;
  while (l > start && r > start && left[l - 1] === right[r - 1]) { l--; r--; }
  append('same', left.slice(0, start).join(''));
  if ((l - start + 1) * (r - start + 1) > 1_000_000) {
    append('removed', left.slice(start, l).join(''));
    append('added', right.slice(start, r).join(''));
  } else {
    const stride = r - start + 1, sizes = new Uint32Array((l - start + 1) * stride);
    const at = (i, j) => (i - start) * stride + j - start;
    for (let i = l - 1; i >= start; i--) {
      for (let j = r - 1; j >= start; j--) {
        sizes[at(i, j)] = left[i] === right[j] ? 1 + sizes[at(i + 1, j + 1)]
          : Math.max(sizes[at(i + 1, j)], sizes[at(i, j + 1)]);
      }
    }
    let i = start, j = start;
    while (i < l || j < r) {
      if (i < l && j < r && left[i] === right[j]) { append('same', left[i++]); j++; }
      else if (i < l && (j === r || sizes[at(i + 1, j)] >= sizes[at(i, j + 1)])) append('removed', left[i++]);
      else append('added', right[j++]);
    }
  }
  append('same', left.slice(l).join(''));
  return chunks;
}
