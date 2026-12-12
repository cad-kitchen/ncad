const littleEndian = new Uint8Array(new Uint16Array([1]).buffer)[0] === 1;
const utf8 = new TextDecoder('utf-8', {fatal: true});

export function decodeMesh(input) {
  const buffer = ArrayBuffer.isView(input)
    ? input.buffer.slice(input.byteOffset, input.byteOffset + input.byteLength) : input;
  if (!(buffer instanceof ArrayBuffer) || buffer.byteLength < 32) throw Error('Truncated NCADMESH packet');
  const data = new DataView(buffer);
  const magic = utf8.decode(new Uint8Array(buffer, 0, 8));
  const version = data.getUint32(8, true), jsonLength = data.getUint32(12, true);
  const vertexCount = data.getUint32(16, true), triangleCount = data.getUint32(20, true);
  const positionOffset = data.getUint32(24, true), indexOffset = data.getUint32(28, true);
  if (magic !== 'NCADMESH' || version !== 1 || jsonLength > 65536 ||
      positionOffset !== Math.ceil((32 + jsonLength) / 8) * 8 ||
      indexOffset !== positionOffset + vertexCount * 24 ||
      buffer.byteLength !== indexOffset + triangleCount * 12 || buffer.byteLength > 64 * 1024 * 1024) {
    throw Error('Invalid NCADMESH version, offsets or length');
  }
  const metadata = JSON.parse(utf8.decode(new Uint8Array(buffer, 32, jsonLength)));
  const positions = littleEndian ? new Float64Array(buffer, positionOffset, vertexCount * 3)
    : Float64Array.from({length: vertexCount * 3}, (_, i) => data.getFloat64(positionOffset + i * 8, true));
  const indices = littleEndian ? new Int32Array(buffer, indexOffset, triangleCount * 3)
    : Int32Array.from({length: triangleCount * 3}, (_, i) => data.getInt32(indexOffset + i * 4, true));
  if (positions.some(x => !Number.isFinite(x)) || indices.some(i => i < 0 || i >= vertexCount)) {
    throw Error('Invalid mesh coordinate or index');
  }
  return {metadata, positions, indices, vertexCount, triangleCount};
}

