#!/usr/bin/env bash
set -euo pipefail

upper_ascii() {
    printf '%s' "$1" | tr '[:lower:]' '[:upper:]'
}

NATIVE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VERSION="${WASMTIME_VERSION:-51.0.0}"
RUST_VERSION="${WASMTIME_RUST_VERSION:-1.97.0}"
OPT_LEVEL="${WASMTIME_OPT_LEVEL:-s}"
COMPILER_OPT_LEVEL="${WASMTIME_COMPILER_OPT_LEVEL:-3}"
PARALLEL_COMPILATION="${WASMTIME_FEATURE_PARALLEL_COMPILATION:-ON}"
UNWIND_TABLES="${WASMTIME_UNWIND_TABLES:-0}"
DEPS="$NATIVE_DIR/.deps"
SOURCE="$DEPS/wasmtime-src-v${VERSION}"
SOURCE_ARCHIVE="$DEPS/wasmtime-v${VERSION}-src.tar.gz"
SLIM="$DEPS/slim"
PRIVATE_RUSTUP="$DEPS/rustup"
PRIVATE_CARGO="$DEPS/cargo"
RUSTUP_INIT="$DEPS/rustup-init"
PROFILE_MARKER_BEGIN="# BEGIN wasmtime-kmp compact compiler profile"
PROFILE_MARKER_END="# END wasmtime-kmp compact compiler profile"

host_jobs() {
    if command -v nproc >/dev/null 2>&1; then nproc; return; fi
    if command -v sysctl >/dev/null 2>&1; then sysctl -n hw.ncpu 2>/dev/null && return; fi
    printf '4\n'
}

file_sha256() {
    if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'; return; fi
    shasum -a 256 "$1" | awk '{print $1}'
}

file_size() {
    if stat -c %s "$1" >/dev/null 2>&1; then stat -c %s "$1"; return; fi
    stat -f %z "$1"
}

find_konan_dependency() {
    local pattern="$1"
    local candidate
    for candidate in "$HOME"/.konan/dependencies/$pattern; do
        if [[ -d "$candidate" ]]; then printf '%s\n' "$candidate"; return; fi
    done
    echo "Kotlin/Native dependency not found: $pattern" >&2
    exit 1
}

is_windows_host() {
    case "$(uname -s)" in
        MINGW*|MSYS*|CYGWIN*) return 0 ;;
        *) return 1 ;;
    esac
}

find_windows_native_tool() {
    local tool="$1"
    local override_var="WASMTIME_WINDOWS_$(upper_ascii "$tool")"
    local override="${!override_var:-}"
    if [[ -n "$override" ]]; then
        [[ -x "$override" ]] || { echo "$override_var is not executable: $override" >&2; exit 1; }
        printf '%s\n' "$override"
        return
    fi
    if is_windows_host; then
        command -v "$tool" >/dev/null 2>&1 || { echo "Windows native tool not found: $tool" >&2; exit 1; }
        printf '%s\n' "$tool"
        return
    fi
    local bin="${WASMTIME_WINDOWS_TOOLCHAIN_BIN:-C:/msys64/mingw64/bin}"
    local candidate="$bin/$tool.exe"
    if [[ -x "$candidate" ]]; then
        printf '%s\n' "$candidate"
        return
    fi
    command -v "$tool" >/dev/null 2>&1 || { echo "Windows native tool not found: $tool" >&2; exit 1; }
    command -v "$tool"
}

create_windows_linker() {
    if is_windows_host; then
        find_windows_native_tool gcc
        return
    fi
    local mingw="$(find_konan_dependency 'msys2-mingw-w64-x86_64-*')"
    local llvm="$(find_konan_dependency 'llvm-*-x86_64-linux-essentials-*')"
    local clang="$llvm/bin/clang"
    [[ -x "$clang" ]] || { echo "Kotlin/Native clang not found: $clang" >&2; exit 1; }
    local wrapper="$DEPS/toolchains/x86_64-windows-gnu-clang"
    mkdir -p "$(dirname "$wrapper")"
    cat > "$wrapper" <<EOF
#!/usr/bin/env bash
exec "$clang" --target=x86_64-w64-windows-gnu --sysroot="$mingw" \
  -isystem "$mingw/x86_64-w64-mingw32/include" \
  -L"$mingw/x86_64-w64-mingw32/lib" -L"$mingw/lib" "\$@"
EOF
    chmod +x "$wrapper"
    local dlltool="$DEPS/toolchains/x86_64-w64-mingw32-dlltool"
    local llvm_dlltool="$(command -v llvm-dlltool || true)"
    [[ -n "$llvm_dlltool" ]] || { echo "llvm-dlltool is required for Windows cross builds" >&2; exit 1; }
    cat > "$dlltool" <<EOF
#!/usr/bin/env bash
exec "$llvm_dlltool" "\$@"
EOF
    chmod +x "$dlltool"
    printf '%s\n' "$wrapper"
}

create_apple_linker() {
    local sdk="$1"
    local arch="$2"
    local min_version_flag="${3:-}"
    [[ "$(uname -s)" == "Darwin" ]] || { echo "$sdk builds require macOS/Xcode" >&2; exit 1; }
    local wrapper="$DEPS/toolchains/${sdk}-${arch}-clang"
    mkdir -p "$(dirname "$wrapper")"
    if [[ -n "$min_version_flag" ]]; then
        cat > "$wrapper" <<EOF
#!/usr/bin/env bash
for arg in "\$@"; do
    case "\$arg" in
        -target|--target|--target=*|-m*-version-min=*)
            exec xcrun --sdk "$sdk" clang -arch "$arch" "\$@"
            ;;
    esac
done
exec xcrun --sdk "$sdk" clang -arch "$arch" "$min_version_flag" "\$@"
EOF
    else
        cat > "$wrapper" <<EOF
#!/usr/bin/env bash
exec xcrun --sdk "$sdk" clang -arch "$arch" "\$@"
EOF
    fi
    chmod +x "$wrapper"
    printf '%s\n' "$wrapper"
}

require_tool() {
    if ! command -v "$1" >/dev/null 2>&1; then
        echo "Required tool not found: $1" >&2
        exit 1
    fi
}

ensure_rust_toolchain() {
    if is_windows_host; then
        require_tool cargo
        require_tool rustup
        return
    fi

    mkdir -p "$DEPS"
    if [[ ! -x "$PRIVATE_CARGO/bin/cargo" || ! -x "$PRIVATE_CARGO/bin/rustup" ]]; then
        require_tool curl
        echo "Bootstrapping private Rust ${RUST_VERSION} toolchain for compact Wasmtime..." >&2
        curl -fsSL https://sh.rustup.rs -o "$RUSTUP_INIT"
        chmod +x "$RUSTUP_INIT"
        RUSTUP_HOME="$PRIVATE_RUSTUP" CARGO_HOME="$PRIVATE_CARGO" \
            "$RUSTUP_INIT" -y --profile minimal --default-toolchain "$RUST_VERSION" --no-modify-path
    fi

    export RUSTUP_HOME="$PRIVATE_RUSTUP"
    export CARGO_HOME="$PRIVATE_CARGO"
    export PATH="$PRIVATE_CARGO/bin:$PATH"
}

prepare_source() {
    case "$OPT_LEVEL" in
        3|s|z) ;;
        *)
            echo "WASMTIME_OPT_LEVEL must be one of: 3, s, z" >&2
            exit 2
            ;;
    esac
    case "$COMPILER_OPT_LEVEL" in
        3|s|z) ;;
        *)
            echo "WASMTIME_COMPILER_OPT_LEVEL must be one of: 3, s, z" >&2
            exit 2
            ;;
    esac

    ensure_rust_toolchain
    require_tool cargo
    require_tool rustc
    require_tool rustup
    require_tool cmake
    require_tool curl
    require_tool python3
    require_tool tar

    # Pin the compiler used for generated archives. This also makes a machine
    # with another global default toolchain deterministic.
    rustup toolchain install "$RUST_VERSION" --profile minimal >/dev/null
    export RUSTUP_TOOLCHAIN="$RUST_VERSION"

    if [[ ! -f "$SOURCE/Cargo.toml" ]]; then
        mkdir -p "$DEPS"
        if [[ ! -f "$SOURCE_ARCHIVE" ]]; then
            curl -fL --retry 3 --retry-delay 1 \
                -o "$SOURCE_ARCHIVE" \
                "https://github.com/bytecodealliance/wasmtime/archive/refs/tags/v${VERSION}.tar.gz"
        fi
        rm -rf "$SOURCE"
        mkdir -p "$SOURCE"
        tar -xzf "$SOURCE_ARCHIVE" -C "$SOURCE" --strip-components=1
    fi

    # Size-optimize Wasmtime's own host runtime and Cranelift compiler code.
    # This does not change Cranelift's optimization level for generated guest
    # Wasm machine code. Also patch upstream feature wiring idempotently so
    # Pulley, Component Model, and DWARF debug-info transforms are not linked
    # into compact builds when those features are disabled.
    python3 - "$SOURCE" "$PROFILE_MARKER_BEGIN" "$PROFILE_MARKER_END" "$OPT_LEVEL" "$COMPILER_OPT_LEVEL" <<'PY'
from pathlib import Path
import sys

root = Path(sys.argv[1])
begin = sys.argv[2]
end = sys.argv[3]
opt_level = sys.argv[4]
compiler_opt = sys.argv[5]

def patch_once(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding="utf-8")
    if new in text:
        return
    if old not in text:
        raise RuntimeError(f"Expected snippet not found in {path}:\n{old}")
    path.write_text(text.replace(old, new, 1), encoding="utf-8", newline="\n")

# 1. Root Cargo.toml release profile overrides
root_toml = root / "Cargo.toml"
text = root_toml.read_text(encoding="utf-8")
if begin in text:
    prefix, rest = text.split(begin, 1)
    _, suffix = rest.split(end, 1)
    text = prefix.rstrip() + "\n" + suffix.lstrip("\n")

opt_toml = f'"{opt_level}"' if opt_level in ("s", "z") else opt_level
copt_toml = f'"{compiler_opt}"' if compiler_opt in ("s", "z") else compiler_opt
block = f'''\n{begin}
[profile.release]
opt-level = {opt_toml}
lto = "fat"
codegen-units = 1
panic = "abort"
strip = "debuginfo"
[profile.release.package.cranelift-codegen]
opt-level = {copt_toml}
[profile.release.package.cranelift-frontend]
opt-level = {copt_toml}
[profile.release.package.cranelift-native]
opt-level = {copt_toml}
[profile.release.package.cranelift-assembler-x64]
opt-level = {copt_toml}
[profile.release.package.wasmtime-internal-cranelift]
opt-level = {copt_toml}
[profile.release.package.regalloc2]
opt-level = {copt_toml}
{end}
'''
root_toml.write_text(text.rstrip() + "\n" + block, encoding="utf-8", newline="\n")

# 2. crates/wasmtime/Cargo.toml: gate pulley-interpreter & wasmtime-cranelift/pulley
#    behind the `pulley` feature, and propagate `component-model` to cranelift.
wt_toml = root / "crates/wasmtime/Cargo.toml"
patch_once(
    wt_toml,
    "wasmtime-cranelift = { workspace = true, optional = true, features = ['pulley'] }",
    "wasmtime-cranelift = { workspace = true, optional = true }",
)
patch_once(
    wt_toml,
    "pulley-interpreter = { workspace = true }\n",
    "pulley-interpreter = { workspace = true, optional = true }\n",
)
patch_once(
    wt_toml,
    '''pulley = [
  # Note that this is intentionally empty. This feature is dynamically activated
  # in `build.rs` as well when the host platform does not have Cranelift support
  # for example. That means that dependencies for pulley need to be already
  # activated anyway.
]''',
    '''pulley = [
  "wasmtime-cranelift?/pulley",
  "dep:pulley-interpreter",
  "pulley-interpreter/interp",
  "pulley-interpreter/std",
]''',
)
patch_once(
    wt_toml,
    'component-model = [\n  "wasmtime-environ/component-model",\n',
    'component-model = [\n  "wasmtime-environ/component-model",\n  "wasmtime-cranelift?/component-model",\n',
)
patch_once(
    wt_toml,
    '  "dep:windows-sys",\n  "pulley-interpreter/interp",\n  "dep:wasmtime-unwinder",',
    '  "dep:windows-sys",\n  "dep:wasmtime-unwinder",',
)
patch_once(
    wt_toml,
    "  'wasmtime-fiber?/std',\n  'pulley-interpreter/std',\n  'addr2line?/std',",
    "  'wasmtime-fiber?/std',\n  'addr2line?/std',",
)

# 3. crates/cranelift/Cargo.toml: stop forcing component-model on wasmtime-environ
#    and add optional debug-dwarf feature.
cl_toml = root / "crates/cranelift/Cargo.toml"
patch_once(
    cl_toml,
    '  "compile",\n  "component-model",\n  "gc-drc",',
    '  "compile",\n  "gc-drc",',
)
patch_once(
    cl_toml,
    'trace-log = ["cranelift-codegen/trace-log"]\n',
    'trace-log = ["cranelift-codegen/trace-log"]\ncomponent-model = ["wasmtime-environ/component-model"]\ndebug-dwarf = []\n',
)

# 4. crates/cranelift/build.rs, src/lib.rs, src/alias_region.rs, src/func_environ.rs, src/compiler.rs:
#    stop forcing faux `component-model` cfg and gate component & DWARF debug transform
cl_build = root / "crates/cranelift/build.rs"
patch_once(
    cl_build,
    '    faux_feature("threads");\n    faux_feature("wmemcheck");\n    faux_feature("component-model");\n    faux_feature("incremental-cache");\n',
    '    faux_feature("threads");\n    faux_feature("wmemcheck");\n    faux_feature("incremental-cache");\n',
)

cl_lib = root / "crates/cranelift/src/lib.rs"
patch_once(
    cl_lib,
    "mod component_sync_call;\nmod debug;\n",
    'mod component_sync_call;\n#[cfg(feature = "debug-dwarf")]\nmod debug;\n',
)

cl_alias = root / "crates/cranelift/src/alias_region.rs"
patch_once(
    cl_alias,
    '''    RuntimeDataIndex, StaticModuleIndex, VMOffsets, VmctxArrayIndex as _, WasmCompositeInnerType,
    component::{
        ComponentBuiltinFunctionIndex, LoweredIndex, ResourceIndex, RuntimeCallbackIndex,
        RuntimeComponentInstanceIndex, RuntimeMemoryIndex, RuntimePostReturnIndex,
        RuntimeReallocIndex, VMComponentOffsets,
    },
};''',
    '''    RuntimeDataIndex, StaticModuleIndex, VMOffsets, VmctxArrayIndex as _, WasmCompositeInnerType,
};
#[cfg(feature = "component-model")]
use wasmtime_environ::component::{
    ComponentBuiltinFunctionIndex, LoweredIndex, ResourceIndex, RuntimeCallbackIndex,
    RuntimeComponentInstanceIndex, RuntimeMemoryIndex, RuntimePostReturnIndex,
    RuntimeReallocIndex, VMComponentOffsets,
};''',
)
patch_once(
    cl_alias,
    '''    (@one VMComponentContext $snake:ident static { $($stat:tt)* } dynamic { $($dyn:tt)* }) => {
        define_vmctx_alias_region_helpers!(
            @emit VMComponentContext $snake [ VMComponentOffsets<u8> ]
            static { $($stat)* } dynamic { $($dyn)* }
        );
    };''',
    '''    (@one VMComponentContext $snake:ident static { $($stat:tt)* } dynamic { $($dyn:tt)* }) => {
        emit_vmcomponent_alias_regions!($snake static { $($stat)* } dynamic { $($dyn)* });
    };''',
)
patch_once(
    cl_alias,
    "wasmtime_environ::for_each_vmctx_type!(define_vmctx_alias_region_helpers);\n",
    '''#[cfg(feature = "component-model")]
macro_rules! emit_vmcomponent_alias_regions {
    ($snake:ident static { $($stat:tt)* } dynamic { $($dyn:tt)* }) => {
        define_vmctx_alias_region_helpers!(
            @emit VMComponentContext $snake [ VMComponentOffsets<u8> ]
            static { $($stat)* } dynamic { $($dyn)* }
        );
    };
}
#[cfg(not(feature = "component-model"))]
macro_rules! emit_vmcomponent_alias_regions {
    ($($t:tt)*) => {};
}
wasmtime_environ::for_each_vmctx_type!(define_vmctx_alias_region_helpers);
''',
)
patch_once(
    cl_alias,
    "impl AliasRegions<VMComponentOffsets<u8>> {\n",
    '#[cfg(feature = "component-model")]\nimpl AliasRegions<VMComponentOffsets<u8>> {\n',
)

cl_func_env = root / "crates/cranelift/src/func_environ.rs"
patch_once(
    cl_func_env,
    '''                Some(KnownGlobal::ComponentInstanceFlags(instance)) => self
                    .alias_regions
                    .vmcomponent()
                    .may_leave(instance)
                    .region(func),''',
    '''                #[cfg(feature = "component-model")]
                Some(KnownGlobal::ComponentInstanceFlags(instance)) => self
                    .alias_regions
                    .vmcomponent()
                    .may_leave(instance)
                    .region(func),''',
)
patch_once(
    cl_func_env,
    '''            Some(KnownFunc::FuncKey(key @ FuncKey::UnsafeIntrinsic(..))) => key,''',
    '''            #[cfg(feature = "component-model")]
            Some(KnownFunc::FuncKey(key @ FuncKey::UnsafeIntrinsic(..))) => key,''',
)
patch_once(
    cl_func_env,
    '''            Some(KnownFunc::FuncKey(FuncKey::UnsafeIntrinsic(abi, intrinsic))) => {''',
    '''            #[cfg(feature = "component-model")]
            Some(KnownFunc::FuncKey(FuncKey::UnsafeIntrinsic(abi, intrinsic))) => {''',
)

cl_comp = root / "crates/cranelift/src/compiler.rs"
patch_once(
    cl_comp,
    "use crate::debug::DwarfSectionRelocTarget;\n",
    '#[cfg(feature = "debug-dwarf")]\nuse crate::debug::DwarfSectionRelocTarget;\n',
)
patch_once(
    cl_comp,
    "pub(crate) mod component;\n",
    '#[cfg(feature = "component-model")]\npub(crate) mod component;\n',
)
patch_once(
    cl_comp,
    '''            FuncKey::ResourceDropTrampoline => {''',
    '''            #[cfg(feature = "component-model")]
            FuncKey::ResourceDropTrampoline => {''',
)
patch_once(
    cl_comp,
    '''            FuncKey::ComponentTrampoline(..) | FuncKey::UnsafeIntrinsic(..) => {''',
    '''            #[cfg(feature = "component-model")]
            FuncKey::ComponentTrampoline(..) | FuncKey::UnsafeIntrinsic(..) => {''',
)
patch_once(
    cl_comp,
    '''                    FuncKey::UnsafeIntrinsic(..) => true,''',
    '''                    #[cfg(feature = "component-model")]
                    FuncKey::UnsafeIntrinsic(..) => true,''',
)
patch_once(
    cl_comp,
    '''                    FuncKey::UnsafeIntrinsic(..) => {}''',
    '''                    #[cfg(feature = "component-model")]
                    FuncKey::UnsafeIntrinsic(..) => {}''',
)
patch_once(
    cl_comp,
    "    fn component_compiler(&self) -> &dyn wasmtime_environ::component::ComponentCompiler {\n        self\n    }\n",
    '    #[cfg(feature = "component-model")]\n    fn component_compiler(&self) -> &dyn wasmtime_environ::component::ComponentCompiler {\n        self\n    }\n',
)
patch_once(
    cl_comp,
    '''    fn append_dwarf<'a>(
        &self,
        obj: &mut Object<'_>,
        translations: &'a PrimaryMap<StaticModuleIndex, ModuleTranslation<'a>>,
        get_func: &'a dyn Fn(
            StaticModuleIndex,
            DefinedFuncIndex,
        ) -> (Option<SymbolId>, &'a (dyn Any + Send + Sync)),
        dwarf_package_bytes: Option<&'a [u8]>,
        tunables: &'a Tunables,
    ) -> Result<()> {
        log::trace!("appending DWARF debug info");''',
    '''    fn append_dwarf<'a>(
        &self,
        obj: &mut Object<'_>,
        translations: &'a PrimaryMap<StaticModuleIndex, ModuleTranslation<'a>>,
        get_func: &'a dyn Fn(
            StaticModuleIndex,
            DefinedFuncIndex,
        ) -> (Option<SymbolId>, &'a (dyn Any + Send + Sync)),
        dwarf_package_bytes: Option<&'a [u8]>,
        tunables: &'a Tunables,
    ) -> Result<()> {
        #[cfg(not(feature = "debug-dwarf"))]
        {
            let _ = (obj, translations, get_func, dwarf_package_bytes, tunables);
            return Ok(());
        }
        #[cfg(feature = "debug-dwarf")]
        {
        log::trace!("appending DWARF debug info");''',
)
patch_once(
    cl_comp,
    '''        Ok(())
    }

    fn create_systemv_cie''',
    '''        Ok(())
        }
    }

    fn create_systemv_cie''',
)

# 5. crates/wasmtime/src/compile.rs: gate component FuncKey arms when component-model is off
wt_compile = root / "crates/wasmtime/src/compile.rs"
patch_once(
    wt_compile,
    "        FuncKey::UnsafeIntrinsic(..) => true,\n",
    '        #[cfg(feature = "component-model")]\n        FuncKey::UnsafeIntrinsic(..) => true,\n',
)
patch_once(
    wt_compile,
    "        FuncKey::ComponentTrampoline(..) | FuncKey::ResourceDropTrampoline => false,\n",
    '        #[cfg(feature = "component-model")]\n        FuncKey::ComponentTrampoline(..) | FuncKey::ResourceDropTrampoline => false,\n',
)

# 6. crates/c-api/cmake/features.cmake: expose gc-copying (already defined in Cargo.toml)
capi_features = root / "crates/c-api/cmake/features.cmake"
patch_once(
    capi_features,
    "feature(gc-drc ON)\nfeature(gc-null ON)\n",
    "feature(gc-drc ON)\nfeature(gc-null ON)\nfeature(gc-copying ON)\n",
)

# 7. crates/wasmtime/src/runtime/store/gc.rs: when StoreLimiter rejects doubling the GC heap
#    (e.g. heap > maxMemoryBytes/2), retry with minimal `pages_needed` instead of trapping OOM.
wt_gc = root / "crates/wasmtime/src/runtime/store/gc.rs"
patch_once(
    wt_gc,
    '''        let pages_needed = bytes_needed.div_ceil(page_size);
        assert!(pages_needed > 0);
        let delta_pages_for_alloc = delta_pages_for_alloc.max(pages_needed);
        assert!(delta_pages_for_alloc > 0);

        // Safety: we pair growing the GC heap with updating its associated
        // `VMMemoryDefinition` in the `VMStoreContext` immediately
        // afterwards.
        unsafe {
            heap.memory
                .grow(delta_pages_for_alloc, limiter)
                .await
                .context(GcHeapGrowthFailed)?
                .ok_or(GcHeapGrowthFailed)?;
        }''',
    '''        let pages_needed = bytes_needed.div_ceil(page_size);
        assert!(pages_needed > 0);
        let mut delta_pages_for_alloc = delta_pages_for_alloc.max(pages_needed);
        assert!(delta_pages_for_alloc > 0);

        // Safety: we pair growing the GC heap with updating its associated
        // `VMMemoryDefinition` in the `VMStoreContext` immediately
        // afterwards.
        let grown = unsafe {
            heap.memory
                .grow(delta_pages_for_alloc, limiter.as_deref_mut())
                .await
        };
        let grown = match grown {
            Ok(Some(prev)) => Ok(Some(prev)),
            _ if delta_pages_for_alloc > pages_needed => {
                delta_pages_for_alloc = pages_needed;
                unsafe { heap.memory.grow(pages_needed, limiter).await }
            }
            other => other,
        };
        grown
            .context(GcHeapGrowthFailed)?
            .ok_or(GcHeapGrowthFailed)?;''',
)

# 8. crates/wasmtime/src/runtime/module.rs: drop redundant ModuleTypes once core
#    module types are registered and canonicalized into the engine TypeRegistry.
wt_module = root / "crates/wasmtime/src/runtime/module.rs"
patch_once(
    wt_module,
    "        let code = try_new::<Arc<_>>(EngineCode::new(code_memory, signatures, types.into())?)?;\n",
    "        drop(types);\n        let code = try_new::<Arc<_>>(EngineCode::new(code_memory, signatures, ModuleTypes::default().into())?)?;\n",
)

# 9. crates/wasmtime/src/runtime/type_registry.rs: use a sparse HashMap instead of a
#    dense TrySecondaryMap indexed by global VMSharedTypeIndex for per-module trampolines.
wt_types = root / "crates/wasmtime/src/runtime/type_registry.rs"
patch_once(
    wt_types,
    "    trampolines: TrySecondaryMap<VMSharedTypeIndex, PackedOption<ModuleInternedTypeIndex>>,\n",
    "    trampolines: HashMap<VMSharedTypeIndex, ModuleInternedTypeIndex>,\n",
)
patch_once(
    wt_types,
    '''        let mut trampolines = TrySecondaryMap::with_capacity(types.len())?;
        for (module_ty, module_trampoline_ty) in module_types.trampoline_types() {
            let shared_ty = types[module_ty];
            let trampoline_shared_ty = registry.trampoline_type(shared_ty);
            trampolines.insert(trampoline_shared_ty, Some(module_trampoline_ty).into())?;
        }''',
    '''        let mut trampolines = TryHashMap::new();
        for (module_ty, module_trampoline_ty) in module_types.trampoline_types() {
            let shared_ty = types[module_ty];
            let trampoline_shared_ty = registry.trampoline_type(shared_ty);
            trampolines.insert(trampoline_shared_ty, module_trampoline_ty)?;
        }''',
)
patch_once(
    wt_types,
    '''        Ok(TypeCollection {
            engine,
            rec_groups,
            types,
            trampolines,
            trace_info,
            types_with_trace_info: types_with_trace_info.into(),
        })''',
    '''        Ok(TypeCollection {
            engine,
            rec_groups,
            types,
            trampolines: trampolines.into(),
            trace_info,
            types_with_trace_info: types_with_trace_info.into(),
        })''',
)
patch_once(
    wt_types,
    "        let trampoline_ty = self.trampolines[ty].expand();\n",
    "        let trampoline_ty = self.trampolines.get(&ty).copied();\n",
)

# 10. crates/environ/src/tunables.rs: omit debug symbol tables, address maps, and
#     DWARF parsing by default in compact .cwasm artifacts.
wt_tunables = root / "crates/environ/src/tunables.rs"
patch_once(
    wt_tunables,
    "            parse_wasm_debuginfo: true,\n",
    "            parse_wasm_debuginfo: false,\n",
)
patch_once(
    wt_tunables,
    "            generate_address_map: true,\n",
    "            generate_address_map: false,\n",
)
patch_once(
    wt_tunables,
    "            debug_symbols: true,\n",
    "            debug_symbols: false,\n",
)
PY
}

ensure_rust_target() {
    local target="$1"
    if ! rustup target list --installed --toolchain "$RUST_VERSION" | grep -qx "$target"; then
        rustup target add "$target" --toolchain "$RUST_VERSION"
    fi
}

find_linux_arm64_tool() {
    local tool="$1"
    local override_var="WASMTIME_LINUX_ARM64_$(upper_ascii "$tool")"
    local override="${!override_var:-}"
    if [[ -n "$override" ]]; then
        [[ -x "$override" ]] || { echo "$override_var is not executable: $override" >&2; exit 1; }
        printf '%s\n' "$override"
        return
    fi
    case "$(uname -m)" in
        aarch64|arm64)
            command -v "$tool" >/dev/null 2>&1 || { echo "Native ARM64 tool not found: $tool" >&2; exit 1; }
            command -v "$tool"
            return
            ;;
    esac
    local path_tool="aarch64-unknown-linux-gnu-$tool"
    if command -v "$path_tool" >/dev/null 2>&1; then
        command -v "$path_tool"
        return
    fi
    local candidate
    for candidate in "$HOME"/.konan/dependencies/aarch64-unknown-linux-gnu-gcc-*/bin/"$path_tool"; do
        if [[ -x "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return
        fi
    done
    echo "Linux ARM64 cross tool not found: $path_tool (set $override_var)" >&2
    exit 1
}

build_target() {
    local triplet="$1"
    local rust_target="$2"
    local target_cc="${3:-}"
    local target_ar="${4:-}"
    local build="$DEPS/slim-build/$triplet"
    local cargo_target="$DEPS/slim-target/$triplet"
    local out="$SLIM/$triplet/lib"
    local archive="$out/libwasmtime.a"
    local stamp="$out/build.stamp"
    local script_hash
    script_hash="$(file_sha256 "$0")"
    local unwind_tables="$UNWIND_TABLES"
    # Windows x86_64 requires SEH unwind tables; rustc rejects -C force-unwind-tables=no.
    if [[ "$rust_target" == *-windows-* ]]; then
        unwind_tables=1
    fi
    local fingerprint="wasmtime=${VERSION};rust=${RUST_VERSION};opt=${OPT_LEVEL};compiler_opt=${COMPILER_OPT_LEVEL};parallel=${PARALLEL_COMPILATION};unwind=${unwind_tables};target=${rust_target};script=${script_hash}"

    if [[ "${WASMTIME_REBUILD_SLIM:-0}" != "1" && -f "$archive" && -f "$stamp" ]] \
        && [[ "$(cat "$stamp")" == "$fingerprint" ]]; then
        echo "compact Wasmtime $triplet is current: $(file_size "$archive") bytes"
        return
    fi

    ensure_rust_target "$rust_target"
    rm -rf "$build"
    mkdir -p "$build" "$out"

    export CARGO_TARGET_DIR="$cargo_target"
    export PATH="$DEPS/toolchains:$PATH"
    # These settings size-optimize the host runtime while retaining Cranelift's
    # normal optimized guest-code generation. LTO and opt-level only affect
    # Wasmtime's own code.
    export CARGO_PROFILE_RELEASE_LTO=fat
    export CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1
    export CARGO_PROFILE_RELEASE_OPT_LEVEL="$OPT_LEVEL"
    export CARGO_PROFILE_RELEASE_PANIC=abort
    export CARGO_PROFILE_RELEASE_STRIP=debuginfo
    local target_rustflags="${RUSTFLAGS:-}"
    if [[ "$unwind_tables" != "1" ]]; then
        target_rustflags="${target_rustflags:+$target_rustflags }-C force-unwind-tables=no"
    fi
    if [[ -n "$target_rustflags" ]]; then
        export RUSTFLAGS="$target_rustflags"
    fi

    if [[ -n "$target_cc" ]]; then
        if [[ "$target_cc" == */* ]]; then
            [[ -x "$target_cc" ]] || { echo "Target compiler not found: $target_cc" >&2; exit 1; }
        else
            command -v "$target_cc" >/dev/null 2>&1 || { echo "Target compiler not found: $target_cc" >&2; exit 1; }
        fi
        local env_suffix="${rust_target//-/_}"
        local env_suffix_upper
        env_suffix_upper="$(upper_ascii "$env_suffix")"
        export "CARGO_TARGET_${env_suffix_upper}_LINKER=$target_cc"
        export "CC_${env_suffix}=$target_cc"
        if [[ -n "$target_ar" ]]; then
            if [[ "$target_ar" == */* ]]; then
                [[ -x "$target_ar" ]] || { echo "Target archiver not found: $target_ar" >&2; exit 1; }
            else
                command -v "$target_ar" >/dev/null 2>&1 || { echo "Target archiver not found: $target_ar" >&2; exit 1; }
            fi
            export "AR_${env_suffix}=$target_ar"
        fi
    fi

    local cmake_toolchain_args=()
    if [[ -n "$target_cc" ]]; then cmake_toolchain_args+=("-DCMAKE_C_COMPILER=$target_cc"); fi
    if [[ -n "$target_ar" ]]; then cmake_toolchain_args+=("-DCMAKE_AR=$target_ar"); fi

    cmake -S "$SOURCE/crates/c-api" -B "$build" \
        "${cmake_toolchain_args[@]}" \
        -DCMAKE_BUILD_TYPE=Release \
        -DWASMTIME_TARGET="$rust_target" \
        -DWASMTIME_DISABLE_ALL_FEATURES=ON \
        -DWASMTIME_FEATURE_CRANELIFT="${WASMTIME_TARGET_CRANELIFT:-ON}" \
        -DWASMTIME_FEATURE_PULLEY="${WASMTIME_TARGET_PULLEY:-OFF}" \
        -DWASMTIME_FEATURE_ASYNC=ON \
        -DWASMTIME_FEATURE_COMPONENT_MODEL=OFF \
        -DWASMTIME_FEATURE_COMPONENT_MODEL_ASYNC=OFF \
        -DWASMTIME_FEATURE_GC=ON \
        -DWASMTIME_FEATURE_GC_COPYING=ON \
        -DWASMTIME_FEATURE_THREADS=OFF \
        -DWASMTIME_FEATURE_PARALLEL_COMPILATION="$PARALLEL_COMPILATION" \
        -DWASMTIME_FEATURE_DISABLE_LOGGING=ON \
        ${WASMTIME_TARGET_CMAKE_ARGS:-}

    cmake --build "$build" -j "${WASMTIME_BUILD_JOBS:-$(host_jobs)}"
    cp "$cargo_target/$rust_target/release/libwasmtime.a" "$archive"
    printf '%s' "$fingerprint" > "$stamp"
    echo "compact Wasmtime $triplet: $(file_size "$archive") bytes"
}

prepare_source

case "${1:-all}" in
    linux-x64)
        build_target x86_64-linux x86_64-unknown-linux-gnu
        ;;
    linux-arm64)
        build_target aarch64-linux aarch64-unknown-linux-gnu \
            "$(find_linux_arm64_tool gcc)" "$(find_linux_arm64_tool ar)"
        ;;
    windows-x64)
        linker="$(create_windows_linker)"
        if is_windows_host; then
            archiver="$(find_windows_native_tool ar)"
        else
            llvm="$(find_konan_dependency 'llvm-*-x86_64-linux-essentials-*')"
            archiver="$llvm/bin/llvm-ar"
        fi
        WASMTIME_TARGET_CMAKE_ARGS="-DCMAKE_SYSTEM_NAME=Windows" \
            build_target x86_64-windows-gnu x86_64-pc-windows-gnu \
            "$linker" "$archiver"
        ;;
    macos-x64)
        linker="$(create_apple_linker macosx x86_64)"
        WASMTIME_TARGET_CMAKE_ARGS="-DCMAKE_SYSTEM_NAME=Darwin -DCMAKE_OSX_SYSROOT=macosx -DCMAKE_OSX_ARCHITECTURES=x86_64" \
            build_target x86_64-macos x86_64-apple-darwin "$linker"
        ;;
    macos-arm64)
        linker="$(create_apple_linker macosx arm64)"
        WASMTIME_TARGET_CMAKE_ARGS="-DCMAKE_SYSTEM_NAME=Darwin -DCMAKE_OSX_SYSROOT=macosx -DCMAKE_OSX_ARCHITECTURES=arm64" \
            build_target aarch64-macos aarch64-apple-darwin "$linker"
        ;;
    ios-arm64)
        linker="$(create_apple_linker iphoneos arm64 -mios-version-min="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}")"
        # Pulley execution still needs the Cranelift feature to translate Wasm
        # into Pulley bytecode. The C bridge forces target=pulley64, so generated
        # guest text is interpreter bytecode rather than executable native code.
        IPHONEOS_DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}" \
        WASMTIME_TARGET_CRANELIFT=ON WASMTIME_TARGET_PULLEY=ON \
        WASMTIME_TARGET_CMAKE_ARGS="-DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT=iphoneos -DCMAKE_OSX_ARCHITECTURES=arm64" \
            build_target aarch64-ios aarch64-apple-ios "$linker"
        ;;
    ios-simulator-arm64)
        linker="$(create_apple_linker iphonesimulator arm64 -mios-simulator-version-min="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}")"
        # Match physical iOS (Pulley bytecode interpreter) so iOS Simulator runs
        # the same execution backend without requiring JIT entitlements.
        IPHONEOS_DEPLOYMENT_TARGET="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}" \
        WASMTIME_TARGET_CRANELIFT=ON WASMTIME_TARGET_PULLEY=ON \
        WASMTIME_TARGET_CMAKE_ARGS="-DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT=iphonesimulator -DCMAKE_OSX_ARCHITECTURES=arm64" \
            build_target aarch64-ios-sim aarch64-apple-ios-sim "$linker"
        ;;
    android-arm64)
        ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/29.0.14206865}"
        toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
        build_target aarch64-android aarch64-linux-android \
            "$toolchain/aarch64-linux-android24-clang" "$toolchain/llvm-ar"
        ;;
    android-x86_64)
        ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/29.0.14206865}"
        toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
        build_target x86_64-android x86_64-linux-android \
            "$toolchain/x86_64-linux-android24-clang" "$toolchain/llvm-ar"
        ;;
    android-all)
        "$0" android-arm64
        "$0" android-x86_64
        ;;
    apple-all)
        "$0" macos-x64
        "$0" macos-arm64
        "$0" ios-arm64
        "$0" ios-simulator-arm64
        ;;
    desktop-all)
        "$0" linux-x64
        "$0" linux-arm64
        "$0" windows-x64
        if [[ "$(uname -s)" == "Darwin" ]]; then "$0" macos-x64; "$0" macos-arm64; fi
        ;;
    all)
        "$0" linux-x64
        "$0" linux-arm64
        "$0" windows-x64
        "$0" android-all
        if [[ "$(uname -s)" == "Darwin" ]]; then "$0" apple-all; fi
        ;;
    *)
        echo "usage: $0 {linux-x64|linux-arm64|windows-x64|macos-x64|macos-arm64|ios-arm64|ios-simulator-arm64|android-arm64|android-x86_64|android-all|apple-all|desktop-all|all}" >&2
        exit 2
        ;;
esac
