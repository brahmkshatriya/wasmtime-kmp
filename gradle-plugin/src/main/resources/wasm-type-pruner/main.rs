use std::{
    collections::{BTreeSet, VecDeque},
    convert::Infallible,
    env,
    error::Error as StdError,
    fs,
    path::Path,
};

use wasm_encoder::{
    reencode::{Error, Reencode},
    EntityType, ExportKind, ExportSection, ImportSection, Module, SectionId, TagSection,
    TypeSection,
};
use wasmparser::{ExternalKind, Parser, Payload, RecGroup, TagType, TypeRef};

const KOTLIN_MODULE_NAME: &str = "<kotlin>";
const KOTLIN_EXCEPTION_TAG_EXPORT: &str = "__wasmtime_kotlin_exception_tag";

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

fn prune(input: &Path, output: &Path, mode: ExceptionTagMode) -> Result<(), Box<dyn StdError>> {
    let bytes = fs::read(input)?;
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

    let saved = bytes.len().saturating_sub(encoded.len());
    let percent = if bytes.is_empty() {
        0.0
    } else {
        100.0 * saved as f64 / bytes.len() as f64
    };
    println!(
        "{}: {} -> {} bytes, types {} -> {} (saved {} bytes, {:.1}%)",
        input.display(),
        bytes.len(),
        encoded.len(),
        plan.original_types,
        plan.retained_types,
        saved,
        percent,
    );
    Ok(())
}


fn print_import_modules(input: &Path) -> Result<(), Box<dyn StdError>> {
    let bytes = fs::read(input)?;
    let mut modules = BTreeSet::new();
    for payload in Parser::new(0).parse_all(&bytes) {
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
            "usage: {} <input.wasm> <output.wasm> [--export-exception-tag|--import-exception-tag] | imports <input.wasm>",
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
    let mode = match args.next() {
        None => ExceptionTagMode::Preserve,
        Some(flag) if flag == "--export-exception-tag" => ExceptionTagMode::Export,
        Some(flag) if flag == "--import-exception-tag" => ExceptionTagMode::Import,
        Some(other) => {
            return Err(format!("unknown option: {}", Path::new(&other).display()).into());
        }
    };
    if args.next().is_some() {
        return Err("prune accepts at most one option after <input.wasm> <output.wasm>".into());
    }
    prune(Path::new(&first), Path::new(&output), mode)
}
