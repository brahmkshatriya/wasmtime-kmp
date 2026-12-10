use std::{
    borrow::Cow,
    collections::{BTreeSet, VecDeque},
    convert::Infallible,
    env,
    error::Error as StdError,
    fs,
    path::Path,
};

use wasm_encoder::{
    reencode::{Error, Reencode},
    CodeSection, DataSection, ElementSection, Elements, EntityType, ExportKind, ExportSection,
    FunctionSection, GlobalSection, ImportSection, Module, SectionId, TagSection, TypeSection,
};
use wasmparser::{
    ElementItems, ElementKind, ExternalKind, Parser, Payload, RecGroup, TagType, TypeRef,
};

const KOTLIN_MODULE_NAME: &str = "<kotlin>";
const KOTLIN_EXCEPTION_TAG_EXPORT: &str = "__wasmtime_kotlin_exception_tag";

fn is_open_world_linkage_export(name: &str) -> bool {
    name.starts_with("__fn$")
        || name.starts_with("__vt$")
        || name.starts_with("__it$")
        || name.starts_with("__rt$")
}

#[derive(Default)]
struct EntityRefCollector {
    funcs: BTreeSet<u32>,
    globals: BTreeSet<u32>,
}

impl Reencode for EntityRefCollector {
    type Error = Infallible;

    fn function_index(&mut self, func: u32) -> Result<u32, Error<Self::Error>> {
        self.funcs.insert(func);
        Ok(func)
    }

    fn global_index(&mut self, global: u32) -> Result<u32, Error<Self::Error>> {
        self.globals.insert(global);
        Ok(global)
    }
}

struct LeafEntityPruner {
    imported_funcs: usize,
    imported_globals: usize,
    keep_funcs: Vec<bool>,
    keep_globals: Vec<bool>,
    func_map: Vec<u32>,
    global_map: Vec<u32>,
    element_segment_count: usize,
}

impl Reencode for LeafEntityPruner {
    type Error = Infallible;

    fn function_index(&mut self, func: u32) -> Result<u32, Error<Self::Error>> {
        let mapped = self.func_map[func as usize];
        assert_ne!(mapped, u32::MAX, "reference to pruned function {func}");
        Ok(mapped)
    }

    fn global_index(&mut self, global: u32) -> Result<u32, Error<Self::Error>> {
        let mapped = self.global_map[global as usize];
        assert_ne!(mapped, u32::MAX, "reference to pruned global {global}");
        Ok(mapped)
    }

    fn parse_import_section(
        &mut self,
        imports: &mut ImportSection,
        section: wasmparser::ImportSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        let mut func_idx = 0usize;
        let mut global_idx = 0usize;
        for import in section.into_imports() {
            let import = import?;
            let keep = match import.ty {
                TypeRef::Func(_) | TypeRef::FuncExact(_) => {
                    let k = self.keep_funcs[func_idx];
                    func_idx += 1;
                    k
                }
                TypeRef::Global(_) => {
                    let k = self.keep_globals[global_idx];
                    global_idx += 1;
                    k
                }
                _ => true,
            };
            if keep {
                self.parse_import(imports, import)?;
            }
        }
        Ok(())
    }

    fn parse_function_section(
        &mut self,
        functions: &mut FunctionSection,
        section: wasmparser::FunctionSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        for (index, ty) in section.into_iter().enumerate() {
            let ty = ty?;
            if self.keep_funcs[self.imported_funcs + index] {
                functions.function(self.type_index(ty)?);
            }
        }
        Ok(())
    }

    fn parse_global_section(
        &mut self,
        globals: &mut GlobalSection,
        section: wasmparser::GlobalSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        for (index, global) in section.into_iter().enumerate() {
            let global = global?;
            if self.keep_globals[self.imported_globals + index] {
                self.parse_global(globals, global)?;
            }
        }
        Ok(())
    }

    fn parse_export_section(
        &mut self,
        exports: &mut ExportSection,
        section: wasmparser::ExportSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        for export in section {
            let export = export?;
            if !is_open_world_linkage_export(export.name) {
                self.parse_export(exports, export)?;
            }
        }
        Ok(())
    }

    fn parse_element(
        &mut self,
        elements: &mut ElementSection,
        element: wasmparser::Element<'_>,
    ) -> Result<(), Error<Self::Error>> {
        if matches!(element.kind, ElementKind::Declared) {
            match element.items {
                ElementItems::Functions(reader) => {
                    let mut mapped = Vec::new();
                    for func in reader {
                        let func = func?;
                        if self.keep_funcs[func as usize] {
                            mapped.push(self.function_index(func)?);
                        }
                    }
                    if !mapped.is_empty() || self.element_segment_count > 1 {
                        elements.declared(Elements::Functions(Cow::Owned(mapped)));
                    }
                }
                ElementItems::Expressions(ref_ty, reader) => {
                    let mut mapped = Vec::new();
                    for expr in reader {
                        let expr = expr?;
                        let mut collector = EntityRefCollector::default();
                        let _ = collector.const_expr(expr.clone())?;
                        let all_live = collector.funcs.iter().all(|&f| self.keep_funcs[f as usize])
                            && collector
                                .globals
                                .iter()
                                .all(|&g| self.keep_globals[g as usize]);
                        if all_live {
                            mapped.push(self.const_expr(expr)?);
                        }
                    }
                    if !mapped.is_empty() || self.element_segment_count > 1 {
                        let encoded_ty = self.ref_type(ref_ty)?;
                        elements.declared(Elements::Expressions(encoded_ty, Cow::Owned(mapped)));
                    }
                }
            }
            Ok(())
        } else {
            wasm_encoder::reencode::utils::parse_element(self, elements, element)
        }
    }

    fn parse_code_section(
        &mut self,
        code: &mut CodeSection,
        section: wasmparser::CodeSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        for (index, body) in section.into_iter().enumerate() {
            let body = body?;
            if self.keep_funcs[self.imported_funcs + index] {
                self.parse_function_body(code, body)?;
            }
        }
        Ok(())
    }
}

struct LeafPruneStats {
    original_exports: usize,
    retained_exports: usize,
    original_funcs: usize,
    retained_funcs: usize,
    original_globals: usize,
    retained_globals: usize,
}

fn prune_leaf_entities(bytes: &[u8]) -> Result<(Vec<u8>, LeafPruneStats), Box<dyn StdError>> {
    let mut imported_funcs = 0usize;
    let mut imported_globals = 0usize;
    let mut defined_func_deps: Vec<(BTreeSet<u32>, BTreeSet<u32>)> = Vec::new();
    let mut defined_global_deps: Vec<(BTreeSet<u32>, BTreeSet<u32>)> = Vec::new();
    let mut root_funcs = BTreeSet::new();
    let mut root_globals = BTreeSet::new();
    let mut original_exports = 0usize;
    let mut retained_exports = 0usize;
    let mut element_segment_count = 0usize;

    for payload in Parser::new(0).parse_all(bytes) {
        match payload? {
            Payload::ImportSection(section) => {
                for import in section.into_imports() {
                    match import?.ty {
                        TypeRef::Func(_) | TypeRef::FuncExact(_) => imported_funcs += 1,
                        TypeRef::Global(_) => imported_globals += 1,
                        _ => {}
                    }
                }
            }
            Payload::GlobalSection(section) => {
                for global in section {
                    let mut collector = EntityRefCollector::default();
                    let mut scratch = GlobalSection::new();
                    collector.parse_global(&mut scratch, global?)?;
                    defined_global_deps.push((collector.funcs, collector.globals));
                }
            }
            Payload::ExportSection(section) => {
                for export in section {
                    let export = export?;
                    original_exports += 1;
                    if !is_open_world_linkage_export(export.name) {
                        retained_exports += 1;
                        match export.kind {
                            ExternalKind::Func | ExternalKind::FuncExact => {
                                root_funcs.insert(export.index);
                            }
                            ExternalKind::Global => {
                                root_globals.insert(export.index);
                            }
                            _ => {}
                        }
                    }
                }
            }
            Payload::StartSection { func, .. } => {
                root_funcs.insert(func);
            }
            Payload::ElementSection(section) => {
                for element in section {
                    let element = element?;
                    element_segment_count += 1;
                    if !matches!(element.kind, ElementKind::Declared) {
                        let mut collector = EntityRefCollector::default();
                        let mut scratch = ElementSection::new();
                        collector.parse_element(&mut scratch, element)?;
                        root_funcs.extend(collector.funcs);
                        root_globals.extend(collector.globals);
                    }
                }
            }
            Payload::DataSection(section) => {
                for datum in section {
                    let mut collector = EntityRefCollector::default();
                    let mut scratch = DataSection::new();
                    collector.parse_data(&mut scratch, datum?)?;
                    root_funcs.extend(collector.funcs);
                    root_globals.extend(collector.globals);
                }
            }
            Payload::CodeSectionEntry(body) => {
                let mut collector = EntityRefCollector::default();
                let mut scratch = CodeSection::new();
                collector.parse_function_body(&mut scratch, body)?;
                defined_func_deps.push((collector.funcs, collector.globals));
            }
            _ => {}
        }
    }

    let total_funcs = imported_funcs + defined_func_deps.len();
    let total_globals = imported_globals + defined_global_deps.len();
    let mut keep_funcs = vec![false; total_funcs];
    let mut keep_globals = vec![false; total_globals];
    let mut func_queue = VecDeque::new();
    let mut global_queue = VecDeque::new();

    for f in root_funcs {
        let idx = f as usize;
        if idx < total_funcs && !keep_funcs[idx] {
            keep_funcs[idx] = true;
            func_queue.push_back(idx);
        }
    }
    for g in root_globals {
        let idx = g as usize;
        if idx < total_globals && !keep_globals[idx] {
            keep_globals[idx] = true;
            global_queue.push_back(idx);
        }
    }

    while !func_queue.is_empty() || !global_queue.is_empty() {
        while let Some(f) = func_queue.pop_front() {
            if f >= imported_funcs {
                let (ref_funcs, ref_globals) = &defined_func_deps[f - imported_funcs];
                for &rf in ref_funcs {
                    let idx = rf as usize;
                    if !keep_funcs[idx] {
                        keep_funcs[idx] = true;
                        func_queue.push_back(idx);
                    }
                }
                for &rg in ref_globals {
                    let idx = rg as usize;
                    if !keep_globals[idx] {
                        keep_globals[idx] = true;
                        global_queue.push_back(idx);
                    }
                }
            }
        }
        while let Some(g) = global_queue.pop_front() {
            if g >= imported_globals {
                let (ref_funcs, ref_globals) = &defined_global_deps[g - imported_globals];
                for &rf in ref_funcs {
                    let idx = rf as usize;
                    if !keep_funcs[idx] {
                        keep_funcs[idx] = true;
                        func_queue.push_back(idx);
                    }
                }
                for &rg in ref_globals {
                    let idx = rg as usize;
                    if !keep_globals[idx] {
                        keep_globals[idx] = true;
                        global_queue.push_back(idx);
                    }
                }
            }
        }
    }

    let mut func_map = vec![u32::MAX; total_funcs];
    let mut next_func = 0u32;
    for (idx, &keep) in keep_funcs.iter().enumerate() {
        if keep {
            func_map[idx] = next_func;
            next_func += 1;
        }
    }

    let mut global_map = vec![u32::MAX; total_globals];
    let mut next_global = 0u32;
    for (idx, &keep) in keep_globals.iter().enumerate() {
        if keep {
            global_map[idx] = next_global;
            next_global += 1;
        }
    }

    let mut pruner = LeafEntityPruner {
        imported_funcs,
        imported_globals,
        keep_funcs,
        keep_globals,
        func_map,
        global_map,
        element_segment_count,
    };
    let mut module = Module::new();
    pruner.parse_core_module(&mut module, Parser::new(0), bytes)?;
    let encoded = module.finish();

    Ok((
        encoded,
        LeafPruneStats {
            original_exports,
            retained_exports,
            original_funcs: total_funcs,
            retained_funcs: next_func as usize,
            original_globals: total_globals,
            retained_globals: next_global as usize,
        },
    ))
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ExceptionTagMode {
    Preserve,
    Export,
    Import,
}

struct TagInspection {
    imported_tags: usize,
    defined_tags: Vec<TagType>,
    has_import_section: bool,
    has_export_section: bool,
    already_exports_kotlin_tag: bool,
}

fn inspect_tags(bytes: &[u8]) -> Result<TagInspection, Box<dyn StdError>> {
    let mut inspection = TagInspection {
        imported_tags: 0,
        defined_tags: Vec::new(),
        has_import_section: false,
        has_export_section: false,
        already_exports_kotlin_tag: false,
    };

    for payload in Parser::new(0).parse_all(bytes) {
        match payload? {
            Payload::ImportSection(section) => {
                inspection.has_import_section = true;
                for import in section.into_imports() {
                    let import = import?;
                    if matches!(import.ty, TypeRef::Tag(_)) {
                        inspection.imported_tags += 1;
                    }
                }
            }
            Payload::TagSection(section) => {
                for tag in section {
                    inspection.defined_tags.push(tag?);
                }
            }
            Payload::ExportSection(section) => {
                inspection.has_export_section = true;
                for export in section {
                    let export = export?;
                    if export.kind == ExternalKind::Tag
                        && export.name == KOTLIN_EXCEPTION_TAG_EXPORT
                    {
                        inspection.already_exports_kotlin_tag = true;
                    }
                }
            }
            _ => {}
        }
    }

    Ok(inspection)
}

#[derive(Default)]
struct TypeReferenceCollector {
    references: BTreeSet<u32>,
    skip_type_section: bool,
}

impl Reencode for TypeReferenceCollector {
    type Error = Infallible;

    fn type_index(&mut self, ty: u32) -> Result<u32, Error<Self::Error>> {
        self.references.insert(ty);
        Ok(ty)
    }

    fn parse_type_section(
        &mut self,
        types: &mut TypeSection,
        section: wasmparser::TypeSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        if self.skip_type_section {
            Ok(())
        } else {
            wasm_encoder::reencode::utils::parse_type_section(self, types, section)
        }
    }
}

struct TypePruner {
    type_map: Vec<u32>,
    keep_groups: Vec<bool>,
    export_exception_tag: bool,
    import_exception_tag: Option<TagType>,
    has_import_section: bool,
    has_export_section: bool,
    tag_imported: bool,
    tag_exported: bool,
}

impl Reencode for TypePruner {
    type Error = Infallible;

    fn type_index(&mut self, ty: u32) -> Result<u32, Error<Self::Error>> {
        let mapped = self.type_map[ty as usize];
        assert_ne!(mapped, u32::MAX, "reference to pruned type {ty}");
        Ok(mapped)
    }

    fn parse_type_section(
        &mut self,
        types: &mut TypeSection,
        section: wasmparser::TypeSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        for (group_index, group) in section.into_iter().enumerate() {
            let group = group?;
            if self.keep_groups[group_index] {
                self.parse_recursive_type_group(types.ty(), group)?;
            }
        }
        Ok(())
    }

    fn parse_import_section(
        &mut self,
        imports: &mut ImportSection,
        section: wasmparser::ImportSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        wasm_encoder::reencode::utils::parse_import_section(self, imports, section)?;
        if let Some(tag_ty) = self.import_exception_tag {
            let encoded_tag = self.tag_type(tag_ty)?;
            imports.import(
                KOTLIN_MODULE_NAME,
                KOTLIN_EXCEPTION_TAG_EXPORT,
                EntityType::Tag(encoded_tag),
            );
            self.tag_imported = true;
        }
        Ok(())
    }

    fn parse_tag_section(
        &mut self,
        tags: &mut TagSection,
        section: wasmparser::TagSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        if self.import_exception_tag.is_some() {
            Ok(())
        } else {
            wasm_encoder::reencode::utils::parse_tag_section(self, tags, section)
        }
    }

    fn parse_export_section(
        &mut self,
        exports: &mut ExportSection,
        section: wasmparser::ExportSectionReader<'_>,
    ) -> Result<(), Error<Self::Error>> {
        wasm_encoder::reencode::utils::parse_export_section(self, exports, section)?;
        if self.export_exception_tag {
            exports.export(KOTLIN_EXCEPTION_TAG_EXPORT, ExportKind::Tag, 0);
            self.tag_exported = true;
        }
        Ok(())
    }

    fn intersperse_section_hook(
        &mut self,
        module: &mut Module,
        _after: Option<SectionId>,
        before: Option<SectionId>,
    ) -> Result<(), Error<Self::Error>> {
        if !self.has_import_section
            && !self.tag_imported
            && before != Some(SectionId::Type)
            && let Some(tag_ty) = self.import_exception_tag
        {
            let mut imports = ImportSection::new();
            let encoded_tag = self.tag_type(tag_ty)?;
            imports.import(
                KOTLIN_MODULE_NAME,
                KOTLIN_EXCEPTION_TAG_EXPORT,
                EntityType::Tag(encoded_tag),
            );
            module.section(&imports);
            self.tag_imported = true;
        }
        if !self.has_export_section
            && self.export_exception_tag
            && !self.tag_exported
            && matches!(
                before,
                None | Some(
                    SectionId::Start
                        | SectionId::Element
                        | SectionId::DataCount
                        | SectionId::Code
                        | SectionId::Data
                )
            )
        {
            let mut exports = ExportSection::new();
            exports.export(KOTLIN_EXCEPTION_TAG_EXPORT, ExportKind::Tag, 0);
            module.section(&exports);
            self.tag_exported = true;
        }
        Ok(())
    }
}

struct PrunePlan {
    keep_groups: Vec<bool>,
    type_map: Vec<u32>,
    original_types: usize,
    retained_types: usize,
}

fn collect_type_groups(bytes: &[u8]) -> Result<Vec<RecGroup>, Box<dyn StdError>> {
    let mut groups = Vec::new();
    for payload in Parser::new(0).parse_all(bytes) {
        if let Payload::TypeSection(section) = payload? {
            for group in section {
                groups.push(group?);
            }
        }
    }
    Ok(groups)
}

fn build_prune_plan(bytes: &[u8]) -> Result<PrunePlan, Box<dyn StdError>> {
    let groups = collect_type_groups(bytes)?;
    let mut type_to_group = Vec::new();
    for (group_index, group) in groups.iter().enumerate() {
        type_to_group.extend(std::iter::repeat_n(group_index, group.types().len()));
    }

    let original_types = type_to_group.len();
    if original_types == 0 {
        return Ok(PrunePlan {
            keep_groups: vec![true; groups.len()],
            type_map: Vec::new(),
            original_types: 0,
            retained_types: 0,
        });
    }

    // First find every type referenced from imports, functions, globals,
    // element/data initializers, and instructions. The type section itself is
    // intentionally skipped here; its dependencies are followed below only
    // for groups that are reachable from these roots.
    let mut roots = TypeReferenceCollector {
        skip_type_section: true,
        ..Default::default()
    };
    let mut ignored_module = Module::new();
    roots.parse_core_module(&mut ignored_module, Parser::new(0), bytes)?;

    let mut keep_groups = vec![false; groups.len()];
    let mut queue = VecDeque::new();
    for &ty in &roots.references {
        let group_index = *type_to_group
            .get(ty as usize)
            .ok_or_else(|| format!("type index {ty} is outside the type section"))?;
        if !keep_groups[group_index] {
            keep_groups[group_index] = true;
            queue.push_back(group_index);
        }
    }

    // WebAssembly GC types can refer to supertypes and to other types in
    // fields/signatures. Keep the complete transitive dependency closure and
    // preserve recursion groups as indivisible units.
    while let Some(group_index) = queue.pop_front() {
        let mut dependencies = TypeReferenceCollector::default();
        let mut scratch = TypeSection::new();
        dependencies.parse_recursive_type_group(scratch.ty(), groups[group_index].clone())?;
        for ty in dependencies.references {
            let dependency_group = *type_to_group
                .get(ty as usize)
                .ok_or_else(|| format!("type index {ty} is outside the type section"))?;
            if !keep_groups[dependency_group] {
                keep_groups[dependency_group] = true;
                queue.push_back(dependency_group);
            }
        }
    }

    let mut type_map = vec![u32::MAX; original_types];
    let mut old_type_index = 0usize;
    let mut new_type_index = 0u32;
    for (group_index, group) in groups.iter().enumerate() {
        let group_len = group.types().len();
        if keep_groups[group_index] {
            for offset in 0..group_len {
                type_map[old_type_index + offset] = new_type_index;
                new_type_index += 1;
            }
        }
        old_type_index += group_len;
    }

    Ok(PrunePlan {
        keep_groups,
        type_map,
        original_types,
        retained_types: new_type_index as usize,
    })
}

fn prune(
    input: &Path,
    output: &Path,
    mode: ExceptionTagMode,
    strip_leaf_exports: bool,
) -> Result<(), Box<dyn StdError>> {
    let original_bytes = fs::read(input)?;
    let (bytes, leaf_stats) = if strip_leaf_exports {
        let (pruned, stats) = prune_leaf_entities(&original_bytes)?;
        (pruned, Some(stats))
    } else {
        (original_bytes.clone(), None)
    };
    let inspection = inspect_tags(&bytes)?;
    let plan = build_prune_plan(&bytes)?;
    let export_exception_tag = mode == ExceptionTagMode::Export
        && inspection.imported_tags == 0
        && inspection.defined_tags.len() == 1
        && !inspection.already_exports_kotlin_tag;
    let import_exception_tag = if mode == ExceptionTagMode::Import
        && inspection.imported_tags == 0
        && inspection.defined_tags.len() == 1
    {
        Some(inspection.defined_tags[0])
    } else {
        None
    };
    let mut pruner = TypePruner {
        type_map: plan.type_map,
        keep_groups: plan.keep_groups,
        export_exception_tag,
        import_exception_tag,
        has_import_section: inspection.has_import_section,
        has_export_section: inspection.has_export_section,
        tag_imported: false,
        tag_exported: false,
    };
    let mut module = Module::new();
    pruner.parse_core_module(&mut module, Parser::new(0), &bytes)?;
    let encoded = module.finish();

    // Never publish an optimization result that the reference parser rejects.
    wasmparser::Validator::new().validate_all(&encoded)?;
    if let Some(parent) = output.parent() {
        fs::create_dir_all(parent)?;
    }
    fs::write(output, &encoded)?;

    let saved = original_bytes.len().saturating_sub(encoded.len());
    let percent = if original_bytes.is_empty() {
        0.0
    } else {
        100.0 * saved as f64 / original_bytes.len() as f64
    };
    if let Some(stats) = leaf_stats {
        println!(
            "{}: {} -> {} bytes, exports {} -> {}, funcs {} -> {}, globals {} -> {}, types {} -> {} (saved {} bytes, {:.1}%)",
            input.display(),
            original_bytes.len(),
            encoded.len(),
            stats.original_exports,
            stats.retained_exports,
            stats.original_funcs,
            stats.retained_funcs,
            stats.original_globals,
            stats.retained_globals,
            plan.original_types,
            plan.retained_types,
            saved,
            percent,
        );
    } else {
        println!(
            "{}: {} -> {} bytes, types {} -> {} (saved {} bytes, {:.1}%)",
            input.display(),
            original_bytes.len(),
            encoded.len(),
            plan.original_types,
            plan.retained_types,
            saved,
            percent,
        );
    }
    Ok(())
}


fn print_import_modules(input: &Path) -> Result<(), Box<dyn StdError>> {
    let bytes = fs::read(input)?;
    let mut modules = BTreeSet::new();
    for payload in Parser::new(0).parse_all(bytes.as_slice()) {
        if let Payload::ImportSection(section) = payload? {
            for import in section.into_imports() {
                modules.insert(import?.module.to_owned());
            }
        }
    }
    for module in modules {
        println!("{module}");
    }
    Ok(())
}

fn main() -> Result<(), Box<dyn StdError>> {
    let mut args = env::args_os();
    let program = args.next().unwrap_or_default();
    let usage = || {
        format!(
            "usage: {} <input.wasm> <output.wasm> [--export-exception-tag|--import-exception-tag] [--strip-leaf-exports] | imports <input.wasm>",
            Path::new(&program).display()
        )
    };
    let first = args.next().ok_or_else(&usage)?;
    if first == "imports" {
        let input = args.next().ok_or("imports requires <input.wasm>")?;
        if args.next().is_some() {
            return Err("imports accepts exactly one input".into());
        }
        return print_import_modules(Path::new(&input));
    }
    let output = args.next().ok_or_else(&usage)?;
    let mut mode = ExceptionTagMode::Preserve;
    let mut strip_leaf_exports = false;
    for flag in args {
        if flag == "--export-exception-tag" {
            if mode != ExceptionTagMode::Preserve {
                return Err("conflicting exception tag options".into());
            }
            mode = ExceptionTagMode::Export;
        } else if flag == "--import-exception-tag" {
            if mode != ExceptionTagMode::Preserve {
                return Err("conflicting exception tag options".into());
            }
            mode = ExceptionTagMode::Import;
        } else if flag == "--strip-leaf-exports" {
            strip_leaf_exports = true;
        } else {
            return Err(format!("unknown option: {}", Path::new(&flag).display()).into());
        }
    }
    prune(Path::new(&first), Path::new(&output), mode, strip_leaf_exports)
}
