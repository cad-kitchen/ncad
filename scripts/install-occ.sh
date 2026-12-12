#!/usr/bin/env bash
set -euo pipefail

# Build the OCCT version used by nCAD into the repository cache.
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
occ_dir="$repo_root/.cache/occt-8.0.1"
occ_commit=b8f597c677811d1f9f4d8a97f5ae2825c0353a42
occ_sha256=dba62b81078dd43cec23feba89432be301582341001edad1b93342ad8bda35ea
toolkits="${OCC_BUILD_TOOLKITS:-TKPrim;TKTopAlgo;TKBRep;TKMath;TKernel;TKDESTEP;TKOffset;TKMesh;TKHLR}"
if [[ "$(uname -s)" == Darwin ]]; then
  install_rpath=@loader_path
  checksum=(shasum -a 256)
else
  install_rpath='$ORIGIN'
  checksum=(sha256sum)
fi
mkdir -p "$occ_dir"

if [[ ! -f "$occ_dir/source.tar.gz" ]]; then
  curl -fL --retry 3 --connect-timeout 20 \
    "https://codeload.github.com/Open-Cascade-SAS/OCCT/tar.gz/$occ_commit" \
    -o "$occ_dir/source.tar.gz.download"
  printf '%s  %s\n' "$occ_sha256" "$occ_dir/source.tar.gz.download" | "${checksum[@]}" -c -
  mv "$occ_dir/source.tar.gz.download" "$occ_dir/source.tar.gz"
fi
printf '%s  %s\n' "$occ_sha256" "$occ_dir/source.tar.gz" | "${checksum[@]}" -c -

if [[ ! -f "$occ_dir/source/CMakeLists.txt" ]]; then
  mkdir -p "$occ_dir/source"
  tar -xzf "$occ_dir/source.tar.gz" -C "$occ_dir/source" --strip-components=1
fi

cmake -S "$occ_dir/source" -B "$occ_dir/build" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$occ_dir/install" \
  -DCMAKE_INSTALL_RPATH="$install_rpath" \
  -DCMAKE_EXPORT_NO_PACKAGE_REGISTRY=ON \
  -DBUILD_LIBRARY_TYPE=Shared -DBUILD_USE_PCH=ON \
  -DBUILD_RELEASE_DISABLE_EXCEPTIONS=OFF \
  -DBUILD_MODULE_FoundationClasses=OFF -DBUILD_MODULE_ModelingData=OFF \
  -DBUILD_MODULE_ModelingAlgorithms=OFF -DBUILD_MODULE_Visualization=OFF \
  -DBUILD_MODULE_ApplicationFramework=OFF -DBUILD_MODULE_DataExchange=OFF \
  -DBUILD_MODULE_Draw=OFF \
  -DBUILD_ADDITIONAL_TOOLKITS="$toolkits" \
  -DUSE_TBB=OFF -DUSE_FREETYPE=OFF -DUSE_OPENGL=OFF -DUSE_RAPIDJSON=OFF \
  -DBUILD_GTEST=OFF -DBUILD_DOC_Overview=OFF -DBUILD_DOC_RefMan=OFF \
  -DINSTALL_DIR_INCLUDE=include/opencascade -DINSTALL_DIR_LIB=lib
cmake --build "$occ_dir/build" --parallel "${OCC_BUILD_JOBS:-8}"
cmake --install "$occ_dir/build"
