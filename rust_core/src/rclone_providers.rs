use crate::rclone_bridge::{ProviderField, ProviderInfo, LOCAL_PROVIDER_ID};
use once_cell::sync::Lazy;
use parking_lot::RwLock;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};

// -----------------------------------------------------------------------------
// Category constants
// -----------------------------------------------------------------------------

pub const CAT_CLOUD_DRIVES: &str = "cloud_drives";
pub const CAT_OBJECT_STORAGE: &str = "object_storage";
pub const CAT_PROTOCOLS: &str = "protocols";
pub const CAT_FILE_HOSTS: &str = "file_hosts";
pub const CAT_VIRTUAL: &str = "virtual";

pub fn category_display_label(cat: &str) -> &'static str {
    match cat {
        CAT_CLOUD_DRIVES => "Cloud Drives",
        CAT_OBJECT_STORAGE => "Object Storage & S3",
        CAT_PROTOCOLS => "Protocols & Self-Hosted",
        CAT_FILE_HOSTS => "File Hosts & Media",
        CAT_VIRTUAL => "Virtual & Encrypted",
        _ => "Other Storage",
    }
}

// -----------------------------------------------------------------------------
// Schema & Catalog Models
// -----------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderOptionExample {
    pub value: String,
    pub help: String,
    pub provider: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderSchemaField {
    pub name: String,
    pub label: String,
    pub help: String,
    pub default_value: String,
    pub is_required: bool,
    pub is_password: bool,
    pub is_advanced: bool,
    pub field_type: String,
    pub provider_filter: String,
    pub examples: Vec<ProviderOptionExample>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveProviderSchema {
    pub id: String,
    pub prefix: String,
    pub description: String,
    pub auth_kind: String,
    pub fields: Vec<ProviderSchemaField>,
}

#[derive(Debug, Clone)]
pub struct BuiltinProviderEntry {
    pub id: &'static str,
    pub rclone_type: &'static str,
    pub sub_provider: &'static str,
    pub display_name: &'static str,
    pub description: &'static str,
    pub category: &'static str,
    pub auth_kind: &'static str, // "oauth2" | "credentials" | "s3" | "protocol" | "virtual" | "local"
    pub pin_rank: u16,
    pub aliases: &'static [&'static str],
}

#[derive(Debug, Clone)]
pub struct ProviderSummary {
    pub id: String,
    pub rclone_type: String,
    pub sub_provider: String,
    pub display_name: String,
    pub description: String,
    pub category: String,
    pub auth_kind: String,
    pub pin_rank: u16,
    pub has_live_backend: bool,
    // Pre-lowercased fields for zero-allocation <0.1ms search matching
    id_lower: String,
    rclone_type_lower: String,
    sub_lower: String,
    name_lower: String,
    desc_lower: String,
    cat_lower: String,
    aliases_lower: Vec<String>,
}

static LIVE_PROVIDER_CACHE: Lazy<RwLock<HashMap<String, LiveProviderSchema>>> =
    Lazy::new(|| RwLock::new(HashMap::new()));

static STATIC_SUMMARY_CACHE: Lazy<RwLock<Vec<ProviderSummary>>> =
    Lazy::new(|| RwLock::new(build_summary_cache_entries(&HashMap::new())));

fn truncate_description(raw: &str, max_chars: usize) -> String {
    let trimmed = raw.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_string();
    }
    let keep = max_chars.saturating_sub(1);
    let mut out: String = trimmed.chars().take(keep).collect();
    while out.ends_with(' ') || out.ends_with(',') || out.ends_with('-') {
        out.pop();
    }
    out.push('…');
    out
}

fn build_summary_cache_entries(
    live_map: &HashMap<String, LiveProviderSchema>,
) -> Vec<ProviderSummary> {
    let mut out: Vec<ProviderSummary> =
        Vec::with_capacity(BUILTIN_CATALOG.len() + live_map.len());
    let mut seen_ids: HashSet<String> =
        HashSet::with_capacity(BUILTIN_CATALOG.len() + live_map.len());
    let mut seen_base_types: HashSet<String> = HashSet::with_capacity(BUILTIN_CATALOG.len());

    for b in BUILTIN_CATALOG {
        let id_lower = b.id.to_ascii_lowercase();
        let base_lower = b.rclone_type.to_ascii_lowercase();
        seen_ids.insert(id_lower.clone());
        if b.sub_provider.is_empty() {
            seen_base_types.insert(base_lower.clone());
        }
        let desc = truncate_description(b.description, 64);
        let has_live_backend =
            b.id == LOCAL_PROVIDER_ID || live_map.is_empty() || live_map.contains_key(&base_lower);
        out.push(ProviderSummary {
            id: b.id.to_string(),
            rclone_type: b.rclone_type.to_string(),
            sub_provider: b.sub_provider.to_string(),
            display_name: b.display_name.to_string(),
            description: desc.clone(),
            category: b.category.to_string(),
            auth_kind: b.auth_kind.to_string(),
            pin_rank: b.pin_rank,
            has_live_backend,
            id_lower,
            rclone_type_lower: base_lower,
            sub_lower: b.sub_provider.to_ascii_lowercase(),
            name_lower: b.display_name.to_ascii_lowercase(),
            desc_lower: desc.to_ascii_lowercase(),
            cat_lower: b.category.to_ascii_lowercase(),
            aliases_lower: b.aliases.iter().map(|a| a.to_ascii_lowercase()).collect(),
        });
    }

    for (live_id, live) in live_map.iter() {
        if seen_base_types.contains(live_id) || seen_ids.contains(live_id) {
            continue;
        }
        let cat = classify_category(live_id);
        let display_name = if !live.description.is_empty() {
            truncate_description(&live.description, 42)
        } else {
            humanize_field_label(live_id)
        };
        let desc = truncate_description(&live.description, 64);
        let id_lower = live_id.to_ascii_lowercase();
        out.push(ProviderSummary {
            id: live_id.clone(),
            rclone_type: live_id.clone(),
            sub_provider: String::new(),
            display_name: display_name.clone(),
            description: desc.clone(),
            category: cat.to_string(),
            auth_kind: live.auth_kind.clone(),
            pin_rank: 500,
            has_live_backend: true,
            id_lower: id_lower.clone(),
            rclone_type_lower: id_lower,
            sub_lower: String::new(),
            name_lower: display_name.to_ascii_lowercase(),
            desc_lower: desc.to_ascii_lowercase(),
            cat_lower: cat.to_ascii_lowercase(),
            aliases_lower: Vec::new(),
        });
    }

    out
}

/// Fast O(1) total provider count from the pre-built compact summary cache.
pub fn cached_provider_count() -> usize {
    STATIC_SUMMARY_CACHE.read().len()
}

// -----------------------------------------------------------------------------
// Complete Built-in Rust Fallback Catalog (100% of rclone backends + S3/WebDAV)
// -----------------------------------------------------------------------------

pub static BUILTIN_CATALOG: &[BuiltinProviderEntry] = &[
    // --- Local Device ---
    BuiltinProviderEntry {
        id: LOCAL_PROVIDER_ID,
        rclone_type: LOCAL_PROVIDER_ID,
        sub_provider: "",
        display_name: "Local Device Storage",
        description: "Android internal storage & Downloads",
        category: CAT_PROTOCOLS,
        auth_kind: "local",
        pin_rank: 1,
        aliases: &["device", "internal", "sd", "sdcard", "android", "phone", "downloads"],
    },
    // --- Cloud Drives ---
    BuiltinProviderEntry {
        id: "drive",
        rclone_type: "drive",
        sub_provider: "",
        display_name: "Google Drive",
        description: "Google Drive & Shared Drives",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 10,
        aliases: &["gdrive", "google", "google drive", "teamdrive"],
    },
    BuiltinProviderEntry {
        id: "onedrive",
        rclone_type: "onedrive",
        sub_provider: "",
        display_name: "Microsoft OneDrive",
        description: "OneDrive Personal, Business & SharePoint",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 11,
        aliases: &["microsoft", "ms", "office365", "sharepoint"],
    },
    BuiltinProviderEntry {
        id: "dropbox",
        rclone_type: "dropbox",
        sub_provider: "",
        display_name: "Dropbox",
        description: "Dropbox personal & team cloud storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 12,
        aliases: &["dbx"],
    },
    BuiltinProviderEntry {
        id: "mega",
        rclone_type: "mega",
        sub_provider: "",
        display_name: "MEGA",
        description: "End-to-end encrypted MEGA cloud drive",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 13,
        aliases: &["mega.nz", "meganz"],
    },
    BuiltinProviderEntry {
        id: "protondrive",
        rclone_type: "protondrive",
        sub_provider: "",
        display_name: "Proton Drive",
        description: "Encrypted Swiss cloud storage by Proton",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 14,
        aliases: &["proton", "proton.me", "drive.proton.me"],
    },
    BuiltinProviderEntry {
        id: "box",
        rclone_type: "box",
        sub_provider: "",
        display_name: "Box",
        description: "Box cloud content management",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 20,
        aliases: &["box.com"],
    },
    BuiltinProviderEntry {
        id: "pcloud",
        rclone_type: "pcloud",
        sub_provider: "",
        display_name: "pCloud",
        description: "pCloud US & EU cloud storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 21,
        aliases: &["pcloud.com"],
    },
    BuiltinProviderEntry {
        id: "iclouddrive",
        rclone_type: "iclouddrive",
        sub_provider: "",
        display_name: "iCloud Drive",
        description: "Apple iCloud Drive storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 22,
        aliases: &["icloud", "apple"],
    },
    BuiltinProviderEntry {
        id: "filen",
        rclone_type: "filen",
        sub_provider: "",
        display_name: "Filen",
        description: "Zero-knowledge encrypted cloud storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 23,
        aliases: &["filen.io"],
    },
    BuiltinProviderEntry {
        id: "koofr",
        rclone_type: "koofr",
        sub_provider: "",
        display_name: "Koofr",
        description: "Koofr & Digi Storage cloud drive",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 24,
        aliases: &["koofr.eu", "digistorage"],
    },
    BuiltinProviderEntry {
        id: "jottacloud",
        rclone_type: "jottacloud",
        sub_provider: "",
        display_name: "Jottacloud",
        description: "Norwegian personal & business cloud",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 25,
        aliases: &["jotta"],
    },
    BuiltinProviderEntry {
        id: "yandex",
        rclone_type: "yandex",
        sub_provider: "",
        display_name: "Yandex Disk",
        description: "Yandex Disk cloud storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 26,
        aliases: &["yandex.disk", "yadisk"],
    },
    BuiltinProviderEntry {
        id: "mailru",
        rclone_type: "mailru",
        sub_provider: "",
        display_name: "Mail.ru Cloud",
        description: "Cloud Mail.ru storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 30,
        aliases: &["mail.ru", "cloud.mail.ru"],
    },
    BuiltinProviderEntry {
        id: "kdrive",
        rclone_type: "kdrive",
        sub_provider: "",
        display_name: "Infomaniak kDrive",
        description: "Infomaniak Swiss kDrive cloud",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 31,
        aliases: &["infomaniak"],
    },
    BuiltinProviderEntry {
        id: "huaweidrive",
        rclone_type: "huaweidrive",
        sub_provider: "",
        display_name: "Huawei Drive",
        description: "Huawei Cloud Drive storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 32,
        aliases: &["huawei"],
    },
    BuiltinProviderEntry {
        id: "hidrive",
        rclone_type: "hidrive",
        sub_provider: "",
        display_name: "HiDrive",
        description: "STRATO HiDrive cloud storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 33,
        aliases: &["strato"],
    },
    BuiltinProviderEntry {
        id: "internxt",
        rclone_type: "internxt",
        sub_provider: "",
        display_name: "Internxt",
        description: "Zero-knowledge Internxt Drive",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 34,
        aliases: &["internxt.com"],
    },
    BuiltinProviderEntry {
        id: "opendrive",
        rclone_type: "opendrive",
        sub_provider: "",
        display_name: "OpenDrive",
        description: "OpenDrive cloud storage & backup",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 35,
        aliases: &["opendrive.com"],
    },
    BuiltinProviderEntry {
        id: "seafile",
        rclone_type: "seafile",
        sub_provider: "",
        display_name: "Seafile",
        description: "Self-hosted Seafile cloud server",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 36,
        aliases: &["seafile.com"],
    },
    BuiltinProviderEntry {
        id: "sugarsync",
        rclone_type: "sugarsync",
        sub_provider: "",
        display_name: "SugarSync",
        description: "SugarSync cloud sync & backup",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 37,
        aliases: &[],
    },
    BuiltinProviderEntry {
        id: "zoho",
        rclone_type: "zoho",
        sub_provider: "",
        display_name: "Zoho WorkDrive",
        description: "Zoho WorkDrive team cloud storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 38,
        aliases: &["workdrive"],
    },
    BuiltinProviderEntry {
        id: "drime",
        rclone_type: "drime",
        sub_provider: "",
        display_name: "Drime",
        description: "Drime cloud file storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 39,
        aliases: &["drime.cloud"],
    },
    BuiltinProviderEntry {
        id: "dosya",
        rclone_type: "dosya",
        sub_provider: "",
        display_name: "dosya.dev",
        description: "dosya.dev cloud drive",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 40,
        aliases: &["dosya.dev"],
    },
    BuiltinProviderEntry {
        id: "sharefile",
        rclone_type: "sharefile",
        sub_provider: "",
        display_name: "Citrix ShareFile",
        description: "Citrix ShareFile enterprise storage",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "oauth2",
        pin_rank: 41,
        aliases: &["citrix"],
    },
    BuiltinProviderEntry {
        id: "quatrix",
        rclone_type: "quatrix",
        sub_provider: "",
        display_name: "Quatrix",
        description: "Maytech Quatrix secure file sharing",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 42,
        aliases: &["maytech"],
    },
    BuiltinProviderEntry {
        id: "filescom",
        rclone_type: "filescom",
        sub_provider: "",
        display_name: "Files.com",
        description: "Files.com enterprise file platform",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 43,
        aliases: &["files.com"],
    },
    BuiltinProviderEntry {
        id: "filefabric",
        rclone_type: "filefabric",
        sub_provider: "",
        display_name: "Enterprise File Fabric",
        description: "Storage Made Easy Enterprise File Fabric",
        category: CAT_CLOUD_DRIVES,
        auth_kind: "credentials",
        pin_rank: 44,
        aliases: &["sme", "storagemadeeasy"],
    },
    // --- Object Storage & S3 (including S3 sub-provider shortcuts) ---
    BuiltinProviderEntry {
        id: "s3",
        rclone_type: "s3",
        sub_provider: "",
        display_name: "Amazon S3 & S3-Compatible",
        description: "AWS S3, R2, Wasabi, MinIO, Spaces & more",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 15,
        aliases: &[
            "aws", "r2", "cloudflare", "wasabi", "minio", "spaces", "digitalocean",
            "hetzner", "scaleway", "alibaba", "oss", "huawei", "obs", "tencent", "cos",
            "ovh", "linode", "mega s4", "synology", "c2", "ceph", "dreamhost", "ibm",
        ],
    },
    BuiltinProviderEntry {
        id: "s3:Cloudflare",
        rclone_type: "s3",
        sub_provider: "Cloudflare",
        display_name: "Cloudflare R2",
        description: "Cloudflare R2 S3-compatible object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 16,
        aliases: &["r2", "cloudflare", "cf", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:AWS",
        rclone_type: "s3",
        sub_provider: "AWS",
        display_name: "Amazon Web Services (AWS S3)",
        description: "Amazon S3 cloud object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 17,
        aliases: &["aws", "amazon", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Wasabi",
        rclone_type: "s3",
        sub_provider: "Wasabi",
        display_name: "Wasabi Object Storage",
        description: "Wasabi hot cloud S3 storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 27,
        aliases: &["wasabi", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Minio",
        rclone_type: "s3",
        sub_provider: "Minio",
        display_name: "MinIO",
        description: "Self-hosted MinIO S3 object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 28,
        aliases: &["minio", "s3", "selfhosted"],
    },
    BuiltinProviderEntry {
        id: "s3:DigitalOcean",
        rclone_type: "s3",
        sub_provider: "DigitalOcean",
        display_name: "DigitalOcean Spaces",
        description: "DigitalOcean Spaces S3 object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 29,
        aliases: &["do", "spaces", "digitalocean", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Hetzner",
        rclone_type: "s3",
        sub_provider: "Hetzner",
        display_name: "Hetzner Object Storage",
        description: "Hetzner S3-compatible object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 45,
        aliases: &["hetzner", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Scaleway",
        rclone_type: "s3",
        sub_provider: "Scaleway",
        display_name: "Scaleway Object Storage",
        description: "Scaleway Elements S3 storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 46,
        aliases: &["scaleway", "scw", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Alibaba",
        rclone_type: "s3",
        sub_provider: "Alibaba",
        display_name: "Alibaba Cloud OSS",
        description: "Alibaba Cloud Object Storage Service (OSS)",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 47,
        aliases: &["aliyun", "oss", "alibaba", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:HuaweiOBS",
        rclone_type: "s3",
        sub_provider: "HuaweiOBS",
        display_name: "Huawei Cloud OBS",
        description: "Huawei Object Storage Service",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 48,
        aliases: &["obs", "huawei", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:TencentCOS",
        rclone_type: "s3",
        sub_provider: "TencentCOS",
        display_name: "Tencent Cloud COS",
        description: "Tencent Cloud Object Storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 49,
        aliases: &["cos", "tencent", "qcloud", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:OVHcloud",
        rclone_type: "s3",
        sub_provider: "OVHcloud",
        display_name: "OVHcloud Object Storage",
        description: "OVHcloud S3 object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 50,
        aliases: &["ovh", "ovhcloud", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Linode",
        rclone_type: "s3",
        sub_provider: "Linode",
        display_name: "Linode / Akamai Object Storage",
        description: "Akamai Connected Cloud / Linode S3 storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 51,
        aliases: &["linode", "akamai", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Mega",
        rclone_type: "s3",
        sub_provider: "Mega",
        display_name: "MEGA S4",
        description: "MEGA S4 S3-compatible object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 52,
        aliases: &["megas4", "s4", "mega", "s3"],
    },
    BuiltinProviderEntry {
        id: "s3:Synology",
        rclone_type: "s3",
        sub_provider: "Synology",
        display_name: "Synology C2 Object Storage",
        description: "Synology C2 S3-compatible object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 53,
        aliases: &["synology", "c2", "s3"],
    },
    BuiltinProviderEntry {
        id: "b2",
        rclone_type: "b2",
        sub_provider: "",
        display_name: "Backblaze B2",
        description: "Backblaze B2 native cloud object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 18,
        aliases: &["backblaze", "b2"],
    },
    BuiltinProviderEntry {
        id: "azureblob",
        rclone_type: "azureblob",
        sub_provider: "",
        display_name: "Microsoft Azure Blob",
        description: "Azure Blob Storage containers",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 54,
        aliases: &["azure", "blob", "microsoft"],
    },
    BuiltinProviderEntry {
        id: "azurefiles",
        rclone_type: "azurefiles",
        sub_provider: "",
        display_name: "Microsoft Azure Files",
        description: "Azure Files cloud file shares",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 55,
        aliases: &["azure", "microsoft"],
    },
    BuiltinProviderEntry {
        id: "googlecloudstorage",
        rclone_type: "googlecloudstorage",
        sub_provider: "",
        display_name: "Google Cloud Storage",
        description: "Google Cloud Storage (GCS) buckets",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "oauth2",
        pin_rank: 56,
        aliases: &["gcs", "gcp", "google"],
    },
    BuiltinProviderEntry {
        id: "oracleobjectstorage",
        rclone_type: "oracleobjectstorage",
        sub_provider: "",
        display_name: "Oracle Object Storage",
        description: "Oracle Cloud Infrastructure (OCI) Object Storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 57,
        aliases: &["oci", "oracle"],
    },
    BuiltinProviderEntry {
        id: "storj",
        rclone_type: "storj",
        sub_provider: "",
        display_name: "Storj",
        description: "Storj decentralized cloud object storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 58,
        aliases: &["tardigrade", "storj.io"],
    },
    BuiltinProviderEntry {
        id: "swift",
        rclone_type: "swift",
        sub_provider: "",
        display_name: "OpenStack Swift",
        description: "OpenStack Swift / Rackspace / OVH Swift",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 59,
        aliases: &["openstack", "rackspace"],
    },
    BuiltinProviderEntry {
        id: "qingstor",
        rclone_type: "qingstor",
        sub_provider: "",
        display_name: "QingStor",
        description: "QingCloud Object Storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "s3",
        pin_rank: 60,
        aliases: &["qingcloud"],
    },
    BuiltinProviderEntry {
        id: "netstorage",
        rclone_type: "netstorage",
        sub_provider: "",
        display_name: "Akamai NetStorage",
        description: "Akamai NetStorage HTTP/CMS API",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "credentials",
        pin_rank: 61,
        aliases: &["akamai"],
    },
    BuiltinProviderEntry {
        id: "cloudinary",
        rclone_type: "cloudinary",
        sub_provider: "",
        display_name: "Cloudinary",
        description: "Cloudinary media & asset storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "credentials",
        pin_rank: 62,
        aliases: &["media"],
    },
    BuiltinProviderEntry {
        id: "imagekit",
        rclone_type: "imagekit",
        sub_provider: "",
        display_name: "ImageKit",
        description: "ImageKit.io media library storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "credentials",
        pin_rank: 63,
        aliases: &["imagekit.io"],
    },
    BuiltinProviderEntry {
        id: "hdfs",
        rclone_type: "hdfs",
        sub_provider: "",
        display_name: "HDFS",
        description: "Apache Hadoop Distributed File System",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "protocol",
        pin_rank: 64,
        aliases: &["hadoop"],
    },
    BuiltinProviderEntry {
        id: "sia",
        rclone_type: "sia",
        sub_provider: "",
        display_name: "Sia",
        description: "Sia decentralized storage network",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "credentials",
        pin_rank: 65,
        aliases: &["siacoin"],
    },
    BuiltinProviderEntry {
        id: "shade",
        rclone_type: "shade",
        sub_provider: "",
        display_name: "Shade",
        description: "Shade cloud creative storage",
        category: CAT_OBJECT_STORAGE,
        auth_kind: "credentials",
        pin_rank: 66,
        aliases: &["shade.inc"],
    },
    // --- Protocols & Self-Hosted ---
    BuiltinProviderEntry {
        id: "webdav",
        rclone_type: "webdav",
        sub_provider: "",
        display_name: "WebDAV / Nextcloud / ownCloud",
        description: "WebDAV servers, Nextcloud, ownCloud & SharePoint",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 19,
        aliases: &["nextcloud", "owncloud", "sharepoint", "fastmail", "dav"],
    },
    BuiltinProviderEntry {
        id: "webdav:nextcloud",
        rclone_type: "webdav",
        sub_provider: "nextcloud",
        display_name: "Nextcloud (WebDAV)",
        description: "Self-hosted Nextcloud via WebDAV",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 29,
        aliases: &["nextcloud", "webdav", "selfhosted"],
    },
    BuiltinProviderEntry {
        id: "webdav:owncloud",
        rclone_type: "webdav",
        sub_provider: "owncloud",
        display_name: "ownCloud (WebDAV)",
        description: "Self-hosted ownCloud via WebDAV",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 30,
        aliases: &["owncloud", "webdav", "selfhosted"],
    },
    BuiltinProviderEntry {
        id: "webdav:sharepoint",
        rclone_type: "webdav",
        sub_provider: "sharepoint",
        display_name: "SharePoint (WebDAV)",
        description: "Microsoft SharePoint via WebDAV",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 31,
        aliases: &["sharepoint", "webdav", "microsoft"],
    },
    BuiltinProviderEntry {
        id: "sftp",
        rclone_type: "sftp",
        sub_provider: "",
        display_name: "SFTP / SSH",
        description: "SSH File Transfer Protocol",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 20,
        aliases: &["ssh", "scp", "linux", "server"],
    },
    BuiltinProviderEntry {
        id: "ftp",
        rclone_type: "ftp",
        sub_provider: "",
        display_name: "FTP / FTPS",
        description: "FTP & TLS-encrypted FTPS servers",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 21,
        aliases: &["ftps"],
    },
    BuiltinProviderEntry {
        id: "smb",
        rclone_type: "smb",
        sub_provider: "",
        display_name: "SMB / CIFS",
        description: "Windows / Samba LAN network shares",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 22,
        aliases: &["samba", "cifs", "windows", "lan", "nas"],
    },
    BuiltinProviderEntry {
        id: "http",
        rclone_type: "http",
        sub_provider: "",
        display_name: "HTTP",
        description: "Read-only HTTP / HTTPS directory index",
        category: CAT_PROTOCOLS,
        auth_kind: "protocol",
        pin_rank: 67,
        aliases: &["https", "web", "url"],
    },
    BuiltinProviderEntry {
        id: "memory",
        rclone_type: "memory",
        sub_provider: "",
        display_name: "In-Memory",
        description: "Temporary RAM-backed storage remote",
        category: CAT_PROTOCOLS,
        auth_kind: "virtual",
        pin_rank: 95,
        aliases: &["ram", "tmp"],
    },
    // --- File Hosts & Media ---
    BuiltinProviderEntry {
        id: "googlephotos",
        rclone_type: "googlephotos",
        sub_provider: "",
        display_name: "Google Photos",
        description: "Google Photos library & albums",
        category: CAT_FILE_HOSTS,
        auth_kind: "oauth2",
        pin_rank: 68,
        aliases: &["google photos", "gphotos", "photos"],
    },
    BuiltinProviderEntry {
        id: "pikpak",
        rclone_type: "pikpak",
        sub_provider: "",
        display_name: "PikPak",
        description: "PikPak private cloud drive",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 69,
        aliases: &["mypikpak"],
    },
    BuiltinProviderEntry {
        id: "pixeldrain",
        rclone_type: "pixeldrain",
        sub_provider: "",
        display_name: "Pixeldrain",
        description: "Pixeldrain fast file hosting",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 70,
        aliases: &["pixeldrain.com"],
    },
    BuiltinProviderEntry {
        id: "gofile",
        rclone_type: "gofile",
        sub_provider: "",
        display_name: "Gofile",
        description: "Gofile cloud file hosting",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 71,
        aliases: &["gofile.io"],
    },
    BuiltinProviderEntry {
        id: "putio",
        rclone_type: "putio",
        sub_provider: "",
        display_name: "Put.io",
        description: "Put.io cloud media storage",
        category: CAT_FILE_HOSTS,
        auth_kind: "oauth2",
        pin_rank: 72,
        aliases: &["put.io"],
    },
    BuiltinProviderEntry {
        id: "fichier",
        rclone_type: "fichier",
        sub_provider: "",
        display_name: "1Fichier",
        description: "1Fichier cloud file hosting",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 73,
        aliases: &["1fichier", "1fichier.com"],
    },
    BuiltinProviderEntry {
        id: "filelu",
        rclone_type: "filelu",
        sub_provider: "",
        display_name: "FileLu",
        description: "FileLu cloud storage & file host",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 74,
        aliases: &["filelu.com"],
    },
    BuiltinProviderEntry {
        id: "linkbox",
        rclone_type: "linkbox",
        sub_provider: "",
        display_name: "Linkbox",
        description: "Linkbox cloud file storage",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 75,
        aliases: &["linkbox.to"],
    },
    BuiltinProviderEntry {
        id: "ulozto",
        rclone_type: "ulozto",
        sub_provider: "",
        display_name: "Uloz.to",
        description: "Uloz.to Disk cloud storage",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 76,
        aliases: &["uloz.to"],
    },
    BuiltinProviderEntry {
        id: "premiumizeme",
        rclone_type: "premiumizeme",
        sub_provider: "",
        display_name: "Premiumize.me",
        description: "Premiumize.me cloud storage",
        category: CAT_FILE_HOSTS,
        auth_kind: "oauth2",
        pin_rank: 77,
        aliases: &["premiumize"],
    },
    BuiltinProviderEntry {
        id: "internetarchive",
        rclone_type: "internetarchive",
        sub_provider: "",
        display_name: "Internet Archive",
        description: "archive.org S3-like item storage",
        category: CAT_FILE_HOSTS,
        auth_kind: "credentials",
        pin_rank: 78,
        aliases: &["archive.org", "ia"],
    },
    BuiltinProviderEntry {
        id: "doi",
        rclone_type: "doi",
        sub_provider: "",
        display_name: "DOI",
        description: "Digital Object Identifier repositories (Zenodo, Dataverse)",
        category: CAT_FILE_HOSTS,
        auth_kind: "protocol",
        pin_rank: 79,
        aliases: &["zenodo", "dataverse"],
    },
    // --- Virtual & Encrypted ---
    BuiltinProviderEntry {
        id: "crypt",
        rclone_type: "crypt",
        sub_provider: "",
        display_name: "Crypt Encryption",
        description: "Client-side NaCl encryption over any remote",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 23,
        aliases: &["encrypt", "encrypted", "vault", "e2ee"],
    },
    BuiltinProviderEntry {
        id: "union",
        rclone_type: "union",
        sub_provider: "",
        display_name: "Union Pool",
        description: "Merge multiple remotes into one unified drive",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 80,
        aliases: &["merge", "pool"],
    },
    BuiltinProviderEntry {
        id: "combine",
        rclone_type: "combine",
        sub_provider: "",
        display_name: "Combine Remotes",
        description: "Combine remotes as top-level folders",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 81,
        aliases: &["mount", "virtual"],
    },
    BuiltinProviderEntry {
        id: "chunker",
        rclone_type: "chunker",
        sub_provider: "",
        display_name: "Chunker Split",
        description: "Transparently split large files into chunks",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 82,
        aliases: &["split", "chunks"],
    },
    BuiltinProviderEntry {
        id: "compress",
        rclone_type: "compress",
        sub_provider: "",
        display_name: "Compress",
        description: "Transparent gzip/zstd compression wrapper",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 83,
        aliases: &["gzip", "zstd"],
    },
    BuiltinProviderEntry {
        id: "alias",
        rclone_type: "alias",
        sub_provider: "",
        display_name: "Alias",
        description: "Shortcut alias to a subfolder of another remote",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 84,
        aliases: &["shortcut", "link"],
    },
    BuiltinProviderEntry {
        id: "archive",
        rclone_type: "archive",
        sub_provider: "",
        display_name: "Archive",
        description: "Browse zip/tar archives as a virtual remote",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 85,
        aliases: &["zip", "tar"],
    },
    BuiltinProviderEntry {
        id: "hasher",
        rclone_type: "hasher",
        sub_provider: "",
        display_name: "Hasher",
        description: "Cache file hashes (MD5/SHA1/SHA256) for any remote",
        category: CAT_VIRTUAL,
        auth_kind: "virtual",
        pin_rank: 86,
        aliases: &["checksum", "sha256"],
    },
];

// -----------------------------------------------------------------------------
// Resolution & Normalization Helpers
// -----------------------------------------------------------------------------

/// Normalizes provider IDs and decomposes sub-provider shortcuts:
/// - `"s3:Cloudflare"` -> `("s3", "Cloudflare")`
/// - `"webdav:nextcloud"` -> `("webdav", "nextcloud")`
/// - `"google photos"` -> `("googlephotos", "")`
/// - `"drive"` -> `("drive", "")`
pub fn resolve_provider_shortcut(raw_id: &str) -> (String, String) {
    let trimmed = raw_id.trim();
    if trimmed.is_empty() {
        return (LOCAL_PROVIDER_ID.to_string(), String::new());
    }
    if let Some((base, sub)) = trimmed.split_once(':') {
        let base_norm = normalize_rclone_type(base);
        return (base_norm, sub.trim().to_string());
    }
    if let Some(entry) = BUILTIN_CATALOG
        .iter()
        .find(|e| e.id.eq_ignore_ascii_case(trimmed))
    {
        return (
            entry.rclone_type.to_string(),
            entry.sub_provider.to_string(),
        );
    }
    (normalize_rclone_type(trimmed), String::new())
}

pub fn normalize_rclone_type(raw: &str) -> String {
    let low = raw.trim().to_ascii_lowercase();
    match low.as_str() {
        "google photos" | "google_photos" => "googlephotos".to_string(),
        "google cloud storage" | "gcs" => "googlecloudstorage".to_string(),
        "proton" | "proton_drive" => "protondrive".to_string(),
        "icloud" | "icloud_drive" => "iclouddrive".to_string(),
        "1fichier" => "fichier".to_string(),
        other => other.to_string(),
    }
}

pub fn display_name_for_provider(provider_id: &str) -> String {
    let trimmed = provider_id.trim();
    if let Some(entry) = BUILTIN_CATALOG
        .iter()
        .find(|e| e.id.eq_ignore_ascii_case(trimmed))
    {
        return entry.display_name.to_string();
    }
    let (rclone_type, sub) = resolve_provider_shortcut(trimmed);
    if !sub.is_empty() {
        if let Some(entry) = BUILTIN_CATALOG.iter().find(|e| {
            e.rclone_type.eq_ignore_ascii_case(&rclone_type)
                && e.sub_provider.eq_ignore_ascii_case(&sub)
        }) {
            return entry.display_name.to_string();
        }
        return format!("{} ({})", display_name_for_provider(&rclone_type), sub);
    }
    if let Some(live) = LIVE_PROVIDER_CACHE.read().get(&rclone_type) {
        if !live.description.is_empty() {
            return live.description.clone();
        }
    }
    if let Some(entry) = BUILTIN_CATALOG
        .iter()
        .find(|e| e.rclone_type.eq_ignore_ascii_case(&rclone_type) && e.sub_provider.is_empty())
    {
        return entry.display_name.to_string();
    }
    trimmed.to_string()
}

/// Backends that NEVER use rclone's local loopback OAuth2 browser (`http://127.0.0.1:53682`).
/// Includes API-token, username/password, personal-login-token wizard, S3, protocol, and virtual backends.
pub fn is_non_loopback_oauth_provider(rclone_type: &str) -> bool {
    let id = normalize_rclone_type(rclone_type);
    matches!(
        id.as_str(),
        "local"
            | "memory"
            | "koofr"
            | "mailru"
            | "sugarsync"
            | "iclouddrive"
            | "drime"
            | "jottacloud"
            | "protondrive"
            | "mega"
            | "opendrive"
            | "filescom"
            | "quatrix"
            | "pixeldrain"
            | "gofile"
            | "ulozto"
            | "internetarchive"
            | "linkbox"
            | "filen"
            | "storj"
            | "sia"
            | "s3"
            | "b2"
            | "azureblob"
            | "azurefiles"
            | "oracleobjectstorage"
            | "swift"
            | "qingstor"
            | "netstorage"
            | "cloudinary"
            | "imagekit"
            | "hdfs"
            | "doi"
            | "sftp"
            | "ftp"
            | "webdav"
            | "smb"
            | "http"
            | "fichier"
            | "filelu"
            | "shade"
            | "internxt"
            | "dosya"
            | "seafile"
            | "filefabric"
            | "pikpak"
            | "crypt"
            | "union"
            | "combine"
            | "chunker"
            | "compress"
            | "alias"
            | "archive"
            | "hasher"
    )
}

/// Backends verified to use rclone's loopback browser OAuth2 state machine (`127.0.0.1:53682`).
pub fn is_known_loopback_oauth_provider(rclone_type: &str) -> bool {
    let id = normalize_rclone_type(rclone_type);
    matches!(
        id.as_str(),
        "drive"
            | "dropbox"
            | "onedrive"
            | "box"
            | "pcloud"
            | "yandex"
            | "googlephotos"
            | "googlecloudstorage"
            | "zoho"
            | "hidrive"
            | "huaweidrive"
            | "putio"
            | "sharefile"
            | "kdrive"
            | "premiumizeme"
    )
}

/// Providers that use rclone's multi-step interactive configuration wizard (`config_step`)
/// rather than browser loopback OAuth2 (e.g. Jottacloud personal login token / device setup).
pub fn provider_requires_interactive_wizard(rclone_type: &str) -> bool {
    let id = normalize_rclone_type(rclone_type);
    matches!(id.as_str(), "jottacloud")
}

fn is_oauth_json_token_help(help: &str) -> bool {
    let low = help.to_ascii_lowercase();
    low.contains("oauth access token as a json blob")
        || (low.contains("oauth") && low.contains("json blob"))
}

fn classify_auth_kind(rclone_type: &str, options: &[Value]) -> &'static str {
    let id = normalize_rclone_type(rclone_type);
    if id == LOCAL_PROVIDER_ID {
        return "local";
    }
    if is_known_loopback_oauth_provider(&id) {
        return "oauth2";
    }
    if is_non_loopback_oauth_provider(&id) {
        if let Some(b) = BUILTIN_CATALOG
            .iter()
            .find(|e| e.rclone_type == id && e.sub_provider.is_empty())
        {
            if !b.auth_kind.eq_ignore_ascii_case("oauth2") {
                return b.auth_kind;
            }
        }
        if matches!(
            id.as_str(),
            "s3" | "b2" | "azureblob" | "azurefiles" | "oracleobjectstorage" | "storj" | "swift" | "qingstor"
        ) {
            return "s3";
        }
        if matches!(id.as_str(), "webdav" | "sftp" | "ftp" | "smb" | "http" | "hdfs" | "doi") {
            return "protocol";
        }
        if matches!(
            id.as_str(),
            "crypt" | "union" | "combine" | "chunker" | "compress" | "alias" | "archive" | "hasher" | "memory"
        ) {
            return "virtual";
        }
        return "credentials";
    }
    if let Some(b) = BUILTIN_CATALOG
        .iter()
        .find(|e| e.rclone_type == id && e.sub_provider.is_empty())
    {
        return b.auth_kind;
    }
    if matches!(
        id.as_str(),
        "s3" | "b2" | "azureblob" | "azurefiles" | "oracleobjectstorage" | "storj" | "swift" | "qingstor"
    ) {
        return "s3";
    }
    if matches!(id.as_str(), "webdav" | "sftp" | "ftp" | "smb" | "http" | "hdfs" | "doi") {
        return "protocol";
    }
    if matches!(
        id.as_str(),
        "crypt" | "union" | "combine" | "chunker" | "compress" | "alias" | "archive" | "hasher" | "memory"
    ) {
        return "virtual";
    }
    let has_oauth_json_token = options.iter().any(|opt| {
        let is_token = opt
            .get("Name")
            .and_then(|v| v.as_str())
            .map(|n| n.eq_ignore_ascii_case("token"))
            .unwrap_or(false);
        if !is_token {
            return false;
        }
        let help = opt.get("Help").and_then(|v| v.as_str()).unwrap_or("");
        is_oauth_json_token_help(help)
    });
    if has_oauth_json_token {
        "oauth2"
    } else {
        "credentials"
    }
}

fn map_auth_kind_to_legacy_type(auth_kind: &str) -> &'static str {
    match auth_kind {
        "local" => "local",
        "oauth2" => "oauth",
        "s3" => "s3",
        "protocol" => "webdav",
        _ => "credentials",
    }
}

fn classify_category(rclone_type: &str) -> &'static str {
    let id = normalize_rclone_type(rclone_type);
    if let Some(b) = BUILTIN_CATALOG
        .iter()
        .find(|e| e.rclone_type == id && e.sub_provider.is_empty())
    {
        return b.category;
    }
    match id.as_str() {
        "s3" | "b2" | "azureblob" | "azurefiles" | "googlecloudstorage" | "oracleobjectstorage"
        | "storj" | "swift" | "qingstor" | "netstorage" | "cloudinary" | "imagekit" | "hdfs"
        | "sia" | "shade" => CAT_OBJECT_STORAGE,
        "webdav" | "sftp" | "ftp" | "smb" | "http" | "local" | "memory" => CAT_PROTOCOLS,
        "googlephotos" | "pikpak" | "pixeldrain" | "gofile" | "putio" | "fichier" | "filelu"
        | "linkbox" | "ulozto" | "premiumizeme" | "internetarchive" | "doi" => CAT_FILE_HOSTS,
        "crypt" | "union" | "combine" | "chunker" | "compress" | "alias" | "archive" | "hasher" => {
            CAT_VIRTUAL
        }
        _ => CAT_CLOUD_DRIVES,
    }
}

// -----------------------------------------------------------------------------
// Live Introspection Parser (`RcloneRPC("config/providers", "{}")`)
// -----------------------------------------------------------------------------

/// Parses the JSON returned by `RcloneRPC("config/providers", "{}")` and caches
/// every backend's full option schema in memory (including `Examples`, `Provider` filters,
/// `IsPassword`, `Required`, `Advanced`, `Hide`, and `Type`).
pub fn ingest_live_providers_rpc_response(resp: &Value) -> usize {
    let Some(arr) = resp.get("providers").and_then(|v| v.as_array()) else {
        return 0;
    };

    let mut parsed_map: HashMap<String, LiveProviderSchema> = HashMap::with_capacity(arr.len());

    for item in arr {
        let raw_name = item
            .get("Name")
            .or_else(|| item.get("Prefix"))
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim();
        if raw_name.is_empty() {
            continue;
        }
        let id = normalize_rclone_type(raw_name);
        let prefix = item
            .get("Prefix")
            .and_then(|v| v.as_str())
            .unwrap_or(raw_name)
            .trim()
            .to_string();
        let description = item
            .get("Description")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .trim()
            .to_string();
        let raw_opts = item
            .get("Options")
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();

        let auth_kind = classify_auth_kind(&id, &raw_opts).to_string();
        let mut fields = Vec::with_capacity(raw_opts.len());

        for opt in &raw_opts {
            let opt_name = opt
                .get("Name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            if opt_name.is_empty() {
                continue;
            }
            let hide = opt.get("Hide").and_then(|v| v.as_u64()).unwrap_or(0);
            // Bit 1 (HideConfigurator) hides from interactive config, except preserve `token`
            // for genuine OAuth2 backends so manual token paste still works if needed.
            if (hide & 1) != 0 && !(auth_kind == "oauth2" && opt_name.eq_ignore_ascii_case("token")) {
                continue;
            }
            let is_required = opt
                .get("Required")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            // Never bury a required option under the collapsed Advanced section
            let is_advanced = if is_required {
                false
            } else {
                opt.get("Advanced")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false)
            };
            let is_password = opt
                .get("IsPassword")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            let help = opt
                .get("Help")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .lines()
                .next()
                .unwrap_or("")
                .trim()
                .to_string();
            let provider_filter = opt
                .get("Provider")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .trim()
                .to_string();
            let field_type = opt
                .get("Type")
                .and_then(|v| v.as_str())
                .unwrap_or("string")
                .trim()
                .to_string();
            let default_value = opt
                .get("DefaultStr")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string())
                .or_else(|| {
                    opt.get("Default").and_then(|v| match v {
                        Value::String(s) => Some(s.clone()),
                        Value::Bool(b) => Some(b.to_string()),
                        Value::Number(n) => Some(n.to_string()),
                        _ => None,
                    })
                })
                .unwrap_or_default();

            let mut examples = Vec::new();
            if let Some(ex_arr) = opt.get("Examples").and_then(|v| v.as_array()) {
                for ex in ex_arr {
                    let val = ex
                        .get("Value")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_string();
                    let ex_help = ex
                        .get("Help")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_string();
                    let ex_prov = ex
                        .get("Provider")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_string();
                    if !val.is_empty() || !ex_help.is_empty() {
                        examples.push(ProviderOptionExample {
                            value: val,
                            help: ex_help,
                            provider: ex_prov,
                        });
                    }
                }
            }

            fields.push(ProviderSchemaField {
                label: humanize_field_label(&opt_name),
                name: opt_name,
                help,
                default_value,
                is_required,
                is_password,
                is_advanced,
                field_type,
                provider_filter,
                examples,
            });
        }

        parsed_map.insert(
            id.clone(),
            LiveProviderSchema {
                id,
                prefix,
                description,
                auth_kind,
                fields,
            },
        );
    }

    let count = parsed_map.len();
    let updated_summaries = build_summary_cache_entries(&parsed_map);
    *LIVE_PROVIDER_CACHE.write() = parsed_map;
    *STATIC_SUMMARY_CACHE.write() = updated_summaries;
    count
}

fn humanize_field_label(name: &str) -> String {
    let mut words = Vec::new();
    for part in name.split('_') {
        if part.is_empty() {
            continue;
        }
        let upper = match part.to_ascii_lowercase().as_str() {
            "id" => "ID".to_string(),
            "url" => "URL".to_string(),
            "api" => "API".to_string(),
            "tls" => "TLS".to_string(),
            "ssl" => "SSL".to_string(),
            "ssh" => "SSH".to_string(),
            "acl" => "ACL".to_string(),
            "2fa" => "2FA".to_string(),
            "otp" => "OTP".to_string(),
            _ => {
                let mut chars = part.chars();
                match chars.next() {
                    Some(first) => format!("{}{}", first.to_ascii_uppercase(), chars.as_str()),
                    None => String::new(),
                }
            }
        };
        words.push(upper);
    }
    if words.is_empty() {
        name.to_string()
    } else {
        words.join(" ")
    }
}

/// Evaluates rclone's `Option.Provider` filter syntax (`"AWS,Wasabi"` or `"!AWS,Minio"`).
pub fn matches_rclone_provider_filter(filter: &str, sub_provider: &str) -> bool {
    let f = filter.trim();
    if f.is_empty() {
        return true;
    }
    let sub = sub_provider.trim();
    if sub.is_empty() {
        return true;
    }
    let (negated, list_str) = if let Some(rest) = f.strip_prefix('!') {
        (true, rest)
    } else {
        (false, f)
    };
    let listed = list_str
        .split(',')
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .any(|item| item.eq_ignore_ascii_case(sub));
    if negated {
        !listed
    } else {
        listed
    }
}

// -----------------------------------------------------------------------------
// Fallback Option Schemas (used when librclone.so hasn't populated live schemas)
// -----------------------------------------------------------------------------

fn make_field(
    name: &str,
    label: &str,
    help: &str,
    default_value: &str,
    is_required: bool,
    is_password: bool,
    is_advanced: bool,
    examples: Vec<(&str, &str)>,
) -> ProviderSchemaField {
    ProviderSchemaField {
        name: name.to_string(),
        label: label.to_string(),
        help: help.to_string(),
        default_value: default_value.to_string(),
        is_required,
        is_password,
        is_advanced,
        field_type: "string".to_string(),
        provider_filter: String::new(),
        examples: examples
            .into_iter()
            .map(|(v, h)| ProviderOptionExample {
                value: v.to_string(),
                help: h.to_string(),
                provider: String::new(),
            })
            .collect(),
    }
}

fn fallback_fields_for(rclone_type: &str, sub_provider: &str) -> Vec<ProviderSchemaField> {
    let id = normalize_rclone_type(rclone_type);
    match id.as_str() {
        LOCAL_PROVIDER_ID => Vec::new(),
        "s3" => {
            let default_prov = if sub_provider.is_empty() {
                "AWS"
            } else {
                sub_provider
            };
            let endpoint_help = match sub_provider {
                "Cloudflare" => "https://<ACCOUNT_ID>.r2.cloudflarestorage.com",
                "Wasabi" => "s3.wasabisys.com (or regional endpoint)",
                "DigitalOcean" => "nyc3.digitaloceanspaces.com",
                "Minio" => "https://minio.example.com:9000",
                "Hetzner" => "fsn1.your-objectstorage.com",
                "Scaleway" => "s3.fr-par.scw.cloud",
                "Mega" => "s3.eu-central-1.s4.mega.io",
                _ => "Custom S3 endpoint URL (required for R2, MinIO, Wasabi, etc.)",
            };
            let region_default = if sub_provider.eq_ignore_ascii_case("Cloudflare") {
                "auto"
            } else {
                ""
            };
            vec![
                make_field(
                    "provider",
                    "S3 Provider",
                    "Choose your S3-compatible provider",
                    default_prov,
                    true,
                    false,
                    false,
                    vec![
                        ("AWS", "Amazon Web Services S3"),
                        ("Cloudflare", "Cloudflare R2"),
                        ("Wasabi", "Wasabi Object Storage"),
                        ("Minio", "MinIO Object Storage"),
                        ("DigitalOcean", "DigitalOcean Spaces"),
                        ("Hetzner", "Hetzner Object Storage"),
                        ("Scaleway", "Scaleway Object Storage"),
                        ("Alibaba", "Alibaba Cloud OSS"),
                        ("HuaweiOBS", "Huawei Cloud OBS"),
                        ("TencentCOS", "Tencent Cloud COS"),
                        ("OVHcloud", "OVHcloud Object Storage"),
                        ("Linode", "Linode / Akamai Object Storage"),
                        ("Mega", "MEGA S4 Object Storage"),
                        ("Synology", "Synology C2 Object Storage"),
                        ("Other", "Any other S3-compatible provider"),
                    ],
                ),
                make_field(
                    "access_key_id",
                    "Access Key ID",
                    "S3 access key ID",
                    "",
                    true,
                    false,
                    false,
                    vec![],
                ),
                make_field(
                    "secret_access_key",
                    "Secret Access Key",
                    "S3 secret access key",
                    "",
                    true,
                    true,
                    false,
                    vec![],
                ),
                make_field(
                    "endpoint",
                    "Endpoint",
                    endpoint_help,
                    "",
                    !sub_provider.eq_ignore_ascii_case("AWS") && !sub_provider.is_empty(),
                    false,
                    false,
                    vec![],
                ),
                make_field(
                    "region",
                    "Region",
                    "Region to connect to (use 'auto' for Cloudflare R2)",
                    region_default,
                    false,
                    false,
                    false,
                    vec![
                        ("auto", "Automatic (Cloudflare R2)"),
                        ("us-east-1", "US East (N. Virginia)"),
                        ("eu-central-1", "EU (Frankfurt)"),
                        ("ap-southeast-1", "Asia Pacific (Singapore)"),
                    ],
                ),
                make_field(
                    "acl",
                    "Canned ACL",
                    "Object canned ACL used when uploading",
                    "private",
                    false,
                    false,
                    true,
                    vec![("private", "Private"), ("public-read", "Public Read")],
                ),
            ]
        }
        "b2" => vec![
            make_field("account", "Account ID / Key ID", "Backblaze B2 Account ID or Application Key ID", "", true, false, false, vec![]),
            make_field("key", "Application Key", "Backblaze B2 Application Key", "", true, true, false, vec![]),
            make_field("hard_delete", "Hard Delete", "Permanently delete files instead of hiding", "false", false, false, true, vec![]),
        ],
        "mega" => vec![
            make_field("user", "Email", "MEGA account email address", "", true, false, false, vec![]),
            make_field("pass", "Password", "MEGA account password", "", true, true, false, vec![]),
            make_field("hard_delete", "Hard Delete", "Delete files permanently rather than putting in Rubbish Bin", "false", false, false, true, vec![]),
        ],
        "protondrive" => vec![
            make_field("username", "Username / Email", "Proton account username or email", "", true, false, false, vec![]),
            make_field("password", "Password", "Proton account login password", "", true, true, false, vec![]),
            make_field("2fa", "2FA Code (Optional)", "6-digit TOTP authenticator code if 2FA is enabled", "", false, false, false, vec![]),
            make_field("mailbox_password", "Mailbox Password (Optional)", "Only needed for two-password Proton accounts", "", false, true, true, vec![]),
        ],
        "webdav" => {
            let vendor_default = if sub_provider.is_empty() { "other" } else { sub_provider };
            vec![
                make_field("url", "WebDAV URL", "https://cloud.example.com/remote.php/dav/files/USER/", "", true, false, false, vec![]),
                make_field(
                    "vendor",
                    "Vendor",
                    "WebDAV server vendor",
                    vendor_default,
                    false,
                    false,
                    false,
                    vec![
                        ("nextcloud", "Nextcloud"),
                        ("owncloud", "ownCloud"),
                        ("sharepoint", "SharePoint Online"),
                        ("sharepoint-ntlm", "SharePoint with NTLM"),
                        ("fastmail", "Fastmail Files"),
                        ("rclone", "rclone WebDAV"),
                        ("other", "Other WebDAV site/service"),
                    ],
                ),
                make_field("user", "Username", "WebDAV username", "", false, false, false, vec![]),
                make_field("pass", "Password", "WebDAV password or app password", "", false, true, false, vec![]),
                make_field("bearer_token", "Bearer Token", "Optional bearer token instead of user/pass", "", false, true, true, vec![]),
            ]
        }
        "sftp" => vec![
            make_field("host", "Host", "SSH hostname or IP address", "", true, false, false, vec![]),
            make_field("port", "Port", "SSH port number", "22", false, false, false, vec![]),
            make_field("user", "Username", "SSH login username", "", true, false, false, vec![]),
            make_field("pass", "Password", "SSH password (leave blank if using key_pem)", "", false, true, false, vec![]),
            make_field("key_pem", "Private Key (PEM)", "Raw PEM-encoded SSH private key", "", false, true, true, vec![]),
            make_field("key_file_pass", "Key Passphrase", "Passphrase for encrypted SSH private key", "", false, true, true, vec![]),
        ],
        "ftp" => vec![
            make_field("host", "Host", "FTP server hostname or IP", "", true, false, false, vec![]),
            make_field("port", "Port", "FTP port number", "21", false, false, false, vec![]),
            make_field("user", "Username", "FTP username", "anonymous", true, false, false, vec![]),
            make_field("pass", "Password", "FTP password", "", false, true, false, vec![]),
            make_field("explicit_tls", "Explicit FTPS (TLS)", "Use Explicit FTPS over TLS", "false", false, false, false, vec![("true", "Enabled"), ("false", "Disabled")]),
            make_field("tls", "Implicit FTPS (TLS)", "Use Implicit FTPS over TLS", "false", false, false, true, vec![("true", "Enabled"), ("false", "Disabled")]),
        ],
        "smb" => vec![
            make_field("host", "Host", "SMB server hostname or LAN IP", "", true, false, false, vec![]),
            make_field("port", "Port", "SMB port number", "445", false, false, false, vec![]),
            make_field("user", "Username", "SMB username", "guest", false, false, false, vec![]),
            make_field("pass", "Password", "SMB password", "", false, true, false, vec![]),
            make_field("domain", "Domain", "Windows / Samba domain name", "WORKGROUP", false, false, true, vec![]),
        ],
        "http" => vec![
            make_field("url", "URL", "HTTP/HTTPS directory URL to connect to", "", true, false, false, vec![]),
        ],
        "crypt" => vec![
            make_field("remote", "Remote to Encrypt", "Existing remote:path to wrap (e.g. gdrive_1:vault)", "", true, false, false, vec![]),
            make_field("password", "Encryption Password", "Primary encryption password", "", true, true, false, vec![]),
            make_field("password2", "Salt Password (Optional)", "Secondary salt password for extra security", "", false, true, false, vec![]),
            make_field(
                "filename_encryption",
                "Filename Encryption",
                "How to encrypt filenames",
                "standard",
                false,
                false,
                true,
                vec![("standard", "Standard"), ("obfuscate", "Obfuscate"), ("off", "Off")],
            ),
        ],
        "union" => vec![
            make_field("upstreams", "Upstreams", "Space-separated list of remotes (e.g. gdrive_1: mega_1:)", "", true, false, false, vec![]),
            make_field("action_policy", "Action Policy", "Policy for modifying existing files", "epall", false, false, true, vec![]),
            make_field("create_policy", "Create Policy", "Policy for choosing where new files are written", "epmfs", false, false, true, vec![]),
        ],
        "combine" => vec![
            make_field("upstreams", "Upstreams", "Space-separated map of dir=remote:path", "", true, false, false, vec![]),
        ],
        "chunker" => vec![
            make_field("remote", "Underlying Remote", "Remote:path to wrap with chunking", "", true, false, false, vec![]),
            make_field("chunk_size", "Chunk Size", "Split files larger than this size (e.g. 2G)", "2G", false, false, false, vec![]),
        ],
        "compress" | "alias" | "archive" | "hasher" => vec![
            make_field("remote", "Underlying Remote", "Remote:path to wrap", "", true, false, false, vec![]),
        ],
        "azureblob" | "azurefiles" => vec![
            make_field("account", "Storage Account Name", "Azure storage account name", "", true, false, false, vec![]),
            make_field("key", "Storage Account Key", "Azure storage account key", "", false, true, false, vec![]),
            make_field("sas_url", "SAS URL (Optional)", "Shared Access Signature URL", "", false, true, true, vec![]),
        ],
        "storj" => vec![
            make_field("access_grant", "Access Grant", "Storj DCS serialized access grant", "", true, true, false, vec![]),
        ],
        "koofr" => {
            let default_prov = if sub_provider.is_empty() {
                "koofr"
            } else {
                sub_provider
            };
            let mut kfields = vec![
                make_field(
                    "provider",
                    "Koofr Provider",
                    "Select your Koofr host provider",
                    default_prov,
                    true,
                    false,
                    false,
                    vec![
                        ("koofr", "Koofr (app.koofr.net)"),
                        ("digistorage", "Digi Storage"),
                        ("other", "Other Koofr-compatible host"),
                    ],
                ),
                make_field("user", "Email / Username", "Your Koofr account email address", "", true, false, false, vec![]),
                make_field(
                    "password",
                    "App Password",
                    "Generate an App Password in Koofr Web -> Preferences -> Password",
                    "",
                    true,
                    true,
                    false,
                    vec![],
                ),
            ];
            if default_prov.eq_ignore_ascii_case("other") {
                kfields.push(make_field(
                    "endpoint",
                    "Server Endpoint URL",
                    "Custom Koofr-compatible endpoint URL (e.g. https://app.example.com)",
                    "",
                    true,
                    false,
                    false,
                    vec![],
                ));
            }
            kfields
        }
        "mailru" => vec![
            make_field("user", "Email / Username", "Your Mail.ru account email", "", true, false, false, vec![]),
            make_field("pass", "Password", "Mail.ru password or app password", "", true, true, false, vec![]),
        ],
        "sugarsync" => vec![
            make_field("user", "Username / Email", "Your SugarSync account email", "", true, false, false, vec![]),
            make_field("password", "Password", "Your SugarSync account password", "", true, true, false, vec![]),
            make_field("app_id", "App ID", "SugarSync developer App ID", "", true, false, false, vec![]),
            make_field("access_key_id", "Access Key ID", "SugarSync API Access Key ID", "", true, false, false, vec![]),
            make_field("private_access_key", "Private Access Key", "SugarSync API Private Access Key", "", true, true, false, vec![]),
        ],
        "iclouddrive" => vec![
            make_field("apple_id", "Apple ID", "Your Apple ID email address", "", true, false, false, vec![]),
            make_field("password", "Password", "Your Apple ID password (2FA prompt supported)", "", true, true, false, vec![]),
        ],
        "drime" => vec![
            make_field(
                "access_token",
                "API Access Token",
                "Drime API Access Token from your Drime account settings",
                "",
                true,
                true,
                false,
                vec![],
            ),
        ],
        "filescom" => vec![
            make_field("username", "Username", "Files.com username (required unless using an API Key)", "", false, false, false, vec![]),
            make_field("password", "Password", "Files.com password (required when signing in with username)", "", false, true, false, vec![]),
            make_field("api_key", "API Key", "Files.com API Key (alternative to Username + Password)", "", false, true, false, vec![]),
            make_field("site", "Site / Subdomain (Optional)", "Your Files.com subdomain or custom domain", "", false, false, false, vec![]),
        ],
        "opendrive" => vec![
            make_field("username", "Username", "OpenDrive account username or email", "", true, false, false, vec![]),
            make_field("password", "Password", "OpenDrive account password", "", true, true, false, vec![]),
        ],
        "quatrix" => vec![
            make_field("host", "Host", "Quatrix hostname, e.g. yourcompany.quatrix.it", "", true, false, false, vec![]),
            make_field("api_key", "API Key", "Quatrix API Key from your Maytech Quatrix profile", "", true, true, false, vec![]),
        ],
        "jottacloud" => vec![
            make_field(
                "config_type",
                "Authentication Type",
                "Select Standard (Personal Login Token) for personal Jottacloud accounts",
                "standard",
                false,
                false,
                false,
                vec![
                    ("standard", "Standard authentication (Personal Login Token)"),
                    ("legacy", "Legacy username & password authentication"),
                    ("telia", "Telia Cloud / white-label authentication"),
                ],
            ),
            make_field(
                "config_login_token",
                "Personal Login Token",
                "Generate a Personal Login Token in Jottacloud Account Settings -> Security",
                "",
                false,
                true,
                false,
                vec![],
            ),
        ],
        "zoho" => vec![
            make_field(
                "region",
                "Zoho Region",
                "Zoho data center region for your WorkDrive account",
                "com",
                true,
                false,
                false,
                vec![
                    ("com", "United States (zoho.com)"),
                    ("eu", "Europe (zoho.eu)"),
                    ("in", "India (zoho.in)"),
                    ("jp", "Japan (zoho.jp)"),
                    ("com.au", "Australia (zoho.com.au)"),
                    ("com.cn", "China (zoho.com.cn)"),
                ],
            ),
            make_field("token", "OAuth Token JSON", "JSON token from OAuth browser sign-in", "", false, false, false, vec![]),
            make_field("client_id", "Client ID (Optional)", "Custom OAuth application Client ID", "", false, false, true, vec![]),
            make_field("client_secret", "Client Secret (Optional)", "Custom OAuth application Client Secret", "", false, true, true, vec![]),
        ],
        "pixeldrain" | "gofile" | "fichier" | "filelu" | "linkbox" | "shade" => vec![
            make_field("api_key", "API Key", "Provider API key or access token", "", true, true, false, vec![]),
        ],
        "drive" | "onedrive" | "dropbox" | "box" | "pcloud" | "yandex"
        | "kdrive" | "huaweidrive" | "hidrive" | "sharefile" | "googlecloudstorage"
        | "googlephotos" | "putio" | "premiumizeme" => vec![
            make_field("token", "OAuth Token JSON", "JSON token from `rclone authorize` or OAuth browser helper", "", true, false, false, vec![]),
            make_field("client_id", "Client ID (Optional)", "Custom OAuth application Client ID", "", false, false, true, vec![]),
            make_field("client_secret", "Client Secret (Optional)", "Custom OAuth application Client Secret", "", false, true, true, vec![]),
        ],
        "memory" => Vec::new(),
        _ => vec![
            make_field("user", "Username / Email", "Account username or email", "", false, false, false, vec![]),
            make_field("pass", "Password / API Key", "Account password or API key", "", false, true, false, vec![]),
            make_field("url", "Server URL (Optional)", "Endpoint or host URL if self-hosted", "", false, false, true, vec![]),
        ],
    }
}

// -----------------------------------------------------------------------------
// Native Query, Filtering & Schema Endpoints
// -----------------------------------------------------------------------------

/// Returns a compact, pre-sorted JSON array (< 8 KB) for the Top-Bar Right-Side List View
/// from the pre-built `STATIC_SUMMARY_CACHE` in < 0.1 ms with zero `Options[]` or `aliases[]`.
/// Performs case-insensitive matching across `id`, `rcloneType`, `subProvider`, `displayName`,
/// `description`, `category`, and aliases (e.g. `"r2"`, `"nextcloud"`, `"wasabi"`, `"proton"`).
pub fn query_providers_json(
    search_query: &str,
    category: &str,
    configured_counts: &HashMap<String, usize>,
    rclone_available: bool,
) -> String {
    let q = search_query.trim().to_ascii_lowercase();
    let cat_filter = category.trim().to_ascii_lowercase();
    let only_configured = cat_filter == "configured";
    let filter_by_cat = !cat_filter.is_empty() && cat_filter != "all" && !only_configured;

    let cache = STATIC_SUMMARY_CACHE.read();
    let mut matched: Vec<(&ProviderSummary, usize, u8)> = Vec::with_capacity(cache.len());

    for entry in cache.iter() {
        if filter_by_cat && entry.cat_lower != cat_filter {
            continue;
        }

        let acct_count = configured_counts
            .get(&entry.id)
            .copied()
            .or_else(|| {
                if entry.sub_provider.is_empty() {
                    configured_counts.get(&entry.rclone_type).copied()
                } else {
                    None
                }
            })
            .unwrap_or(0);

        if only_configured && acct_count == 0 {
            continue;
        }

        let exact_boost = compute_summary_match_score(&q, entry);
        if !q.is_empty() && exact_boost == 0 {
            continue;
        }

        matched.push((entry, acct_count, exact_boost));
    }

    // Deterministic native sort:
    // - Searching: higher match quality first, then configured accounts, then pin_rank, then name
    // - Browsing: Local first, then configured accounts (>0), then pin_rank, then name
    matched.sort_by(|a, b| {
        if !q.is_empty() {
            b.2.cmp(&a.2)
                .then_with(|| (b.1 > 0).cmp(&(a.1 > 0)))
                .then_with(|| a.0.pin_rank.cmp(&b.0.pin_rank))
                .then_with(|| a.0.name_lower.cmp(&b.0.name_lower))
        } else {
            let a_local = a.0.id == LOCAL_PROVIDER_ID;
            let b_local = b.0.id == LOCAL_PROVIDER_ID;
            b_local
                .cmp(&a_local)
                .then_with(|| (b.1 > 0).cmp(&(a.1 > 0)))
                .then_with(|| a.0.pin_rank.cmp(&b.0.pin_rank))
                .then_with(|| a.0.name_lower.cmp(&b.0.name_lower))
        }
    });

    // Serialize ultra-compact summary objects (omitting empty subProvider, redundant rcloneType,
    // zero accountCount, and default rcloneReady=true so full catalog stays well under 8 KB).
    let mut json_rows: Vec<Value> = Vec::with_capacity(matched.len());
    for (r, acct_count, _) in matched {
        let mut obj = serde_json::Map::with_capacity(9);
        obj.insert("id".to_string(), Value::String(r.id.clone()));
        if r.rclone_type != r.id {
            obj.insert("rcloneType".to_string(), Value::String(r.rclone_type.clone()));
        }
        if !r.sub_provider.is_empty() {
            obj.insert("subProvider".to_string(), Value::String(r.sub_provider.clone()));
        }
        obj.insert("displayName".to_string(), Value::String(r.display_name.clone()));
        obj.insert("description".to_string(), Value::String(r.description.clone()));
        obj.insert("category".to_string(), Value::String(r.category.clone()));
        obj.insert("authKind".to_string(), Value::String(r.auth_kind.clone()));
        if acct_count > 0 {
            obj.insert("accountCount".to_string(), json!(acct_count));
        }
        let rclone_ready =
            r.id == LOCAL_PROVIDER_ID || (rclone_available && r.has_live_backend);
        if !rclone_ready {
            obj.insert("rcloneReady".to_string(), Value::Bool(false));
        }
        json_rows.push(Value::Object(obj));
    }

    Value::Array(json_rows).to_string()
}

fn compute_summary_match_score(q: &str, entry: &ProviderSummary) -> u8 {
    if q.is_empty() {
        return 1;
    }
    if entry.id_lower.as_str() == q
        || entry.sub_lower.as_str() == q
        || entry.aliases_lower.iter().any(|a| a.as_str() == q)
    {
        return 100;
    }
    if entry.rclone_type_lower.as_str() == q || entry.name_lower.as_str() == q {
        return 90;
    }
    if entry.name_lower.starts_with(q)
        || entry.id_lower.starts_with(q)
        || entry.sub_lower.starts_with(q)
    {
        return 75;
    }
    if entry.aliases_lower.iter().any(|a| a.starts_with(q)) {
        return 70;
    }
    if entry.name_lower.contains(q)
        || entry.id_lower.contains(q)
        || entry.sub_lower.contains(q)
        || entry.aliases_lower.iter().any(|a| a.contains(q))
    {
        return 50;
    }
    if entry.desc_lower.contains(q) || entry.cat_lower.contains(q) {
        return 25;
    }
    0
}

/// Returns the exact visible setup schema for `provider_id` + optional `sub_provider`
/// (e.g., `provider_id = "s3"`, `sub_provider = "Cloudflare"` or `provider_id = "s3:Cloudflare"`).
pub fn get_provider_schema_json(
    provider_id: &str,
    sub_provider_override: &str,
    rclone_available: bool,
) -> String {
    let (rclone_type, parsed_sub) = resolve_provider_shortcut(provider_id);
    let effective_sub = if !sub_provider_override.trim().is_empty() {
        sub_provider_override.trim().to_string()
    } else {
        parsed_sub
    };

    let display_name = if !effective_sub.is_empty() {
        display_name_for_provider(&format!("{}:{}", rclone_type, effective_sub))
    } else {
        display_name_for_provider(&rclone_type)
    };

    let live_cache = LIVE_PROVIDER_CACHE.read();
    let (auth_kind, description, mut fields, from_live) =
        if let Some(live) = live_cache.get(&rclone_type) {
            let filtered: Vec<ProviderSchemaField> = live
                .fields
                .iter()
                .filter(|f| matches_rclone_provider_filter(&f.provider_filter, &effective_sub))
                .map(|f| {
                    let mut cloned = f.clone();
                    if !effective_sub.is_empty() {
                        cloned.examples.retain(|ex| {
                            matches_rclone_provider_filter(&ex.provider, &effective_sub)
                        });
                    }
                    cloned
                })
                .collect();
            (
                live.auth_kind.clone(),
                live.description.clone(),
                filtered,
                true,
            )
        } else {
            let auth = classify_auth_kind(&rclone_type, &[]).to_string();
            let desc = BUILTIN_CATALOG
                .iter()
                .find(|b| {
                    b.rclone_type.eq_ignore_ascii_case(&rclone_type)
                        && (effective_sub.is_empty()
                            || b.sub_provider.eq_ignore_ascii_case(&effective_sub))
                })
                .map(|b| b.description.to_string())
                .unwrap_or_default();
            (
                auth,
                desc,
                fallback_fields_for(&rclone_type, &effective_sub),
                false,
            )
        };

    // Pre-populate sub-provider default into `provider` (S3) or `vendor` (WebDAV)
    if !effective_sub.is_empty() {
        let target_key = if rclone_type == "webdav" {
            "vendor"
        } else {
            "provider"
        };
        for f in &mut fields {
            if f.name.eq_ignore_ascii_case(target_key) {
                f.default_value = effective_sub.clone();
            }
        }
    }

    // Ensure every provider's required / primary setup fields are visible & well-labeled
    normalize_and_augment_schema_fields(&rclone_type, &effective_sub, &mut fields);

    // Collect available sub-providers (from `provider` / `vendor` field examples)
    let sub_providers: Vec<Value> = fields
        .iter()
        .find(|f| f.name == "provider" || f.name == "vendor")
        .map(|f| {
            f.examples
                .iter()
                .map(|ex| {
                    json!({
                        "value": ex.value,
                        "label": if ex.help.is_empty() { ex.value.clone() } else { ex.help.clone() }
                    })
                })
                .collect()
        })
        .unwrap_or_default();

    let requires_oauth = provider_requires_oauth(&rclone_type, &auth_kind, &fields);
    let requires_interactive_wizard = provider_requires_interactive_wizard(&rclone_type);

    json!({
        "providerId": if effective_sub.is_empty() { rclone_type.clone() } else { format!("{}:{}", rclone_type, effective_sub) },
        "rcloneType": rclone_type,
        "subProvider": effective_sub,
        "displayName": display_name,
        "description": description,
        "category": classify_category(&rclone_type),
        "categoryLabel": category_display_label(classify_category(&rclone_type)),
        "authKind": auth_kind,
        "authType": map_auth_kind_to_legacy_type(&auth_kind),
        "requiresOAuth": requires_oauth,
        "requiresInteractiveWizard": requires_interactive_wizard,
        "rcloneReady": rclone_type == LOCAL_PROVIDER_ID || rclone_available,
        "fromLiveSchema": from_live,
        "subProviders": sub_providers,
        "fields": fields
    })
    .to_string()
}

fn upsert_visible_field(
    fields: &mut Vec<ProviderSchemaField>,
    name: &str,
    label: &str,
    help: &str,
    default_value: &str,
    is_required: bool,
    is_password: bool,
    examples: Vec<(&str, &str)>,
    move_to_front: bool,
) {
    if let Some(pos) = fields.iter().position(|f| f.name.eq_ignore_ascii_case(name)) {
        let f = &mut fields[pos];
        f.is_advanced = false;
        if is_required {
            f.is_required = true;
        }
        if is_password {
            f.is_password = true;
        }
        if f.label.trim().is_empty() {
            f.label = label.to_string();
        }
        if f.help.trim().is_empty() && !help.is_empty() {
            f.help = help.to_string();
        }
        if f.default_value.trim().is_empty() && !default_value.is_empty() {
            f.default_value = default_value.to_string();
        }
        if f.examples.is_empty() && !examples.is_empty() {
            f.examples = examples
                .into_iter()
                .map(|(v, h)| ProviderOptionExample {
                    value: v.to_string(),
                    help: h.to_string(),
                    provider: String::new(),
                })
                .collect();
        }
        if move_to_front && pos > 0 {
            let item = fields.remove(pos);
            fields.insert(0, item);
        }
    } else {
        let item = make_field(
            name,
            label,
            help,
            default_value,
            is_required,
            is_password,
            false,
            examples,
        );
        if move_to_front {
            fields.insert(0, item);
        } else {
            fields.push(item);
        }
    }
}

/// Normalizes live or fallback option schemas so required fields are NEVER hidden under Advanced
/// and providers with known credential/region quirks (`koofr`, `mailru`, `sugarsync`, `iclouddrive`,
/// `drime`, `filescom`, `opendrive`, `quatrix`, `jottacloud`, `zoho`) always surface crisp inputs.
fn normalize_and_augment_schema_fields(
    rclone_type: &str,
    effective_sub: &str,
    fields: &mut Vec<ProviderSchemaField>,
) {
    for f in fields.iter_mut() {
        if f.is_required {
            f.is_advanced = false;
        }
    }

    match rclone_type {
        "koofr" => {
            let active_provider = if effective_sub.trim().is_empty() {
                "koofr"
            } else {
                effective_sub.trim()
            };
            if active_provider.eq_ignore_ascii_case("other") {
                upsert_visible_field(
                    fields,
                    "endpoint",
                    "Server Endpoint URL",
                    "Custom Koofr-compatible endpoint URL (e.g. https://app.example.com)",
                    "",
                    true,
                    false,
                    vec![],
                    true,
                );
            } else {
                fields.retain(|f| !f.name.eq_ignore_ascii_case("endpoint"));
            }
            upsert_visible_field(
                fields,
                "password",
                "App Password",
                "Generate an App Password in Koofr Web -> Preferences -> Password",
                "",
                true,
                true,
                vec![],
                true,
            );
            // Always surface the clear Koofr App Password instruction even if live help is brief
            if let Some(pf) = fields.iter_mut().find(|f| f.name.eq_ignore_ascii_case("password")) {
                pf.help = "Generate an App Password in Koofr Web -> Preferences -> Password".to_string();
            }
            upsert_visible_field(
                fields,
                "user",
                "Email / Username",
                "Your Koofr account email address",
                "",
                true,
                false,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "provider",
                "Koofr Provider",
                "Select your Koofr host provider",
                active_provider,
                true,
                false,
                vec![
                    ("koofr", "Koofr (app.koofr.net)"),
                    ("digistorage", "Digi Storage"),
                    ("other", "Other Koofr-compatible host"),
                ],
                true,
            );
        }
        "mailru" => {
            upsert_visible_field(
                fields,
                "pass",
                "Password",
                "Mail.ru password or app password",
                "",
                true,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "user",
                "Email / Username",
                "Your Mail.ru account email",
                "",
                true,
                false,
                vec![],
                true,
            );
        }
        "sugarsync" => {
            upsert_visible_field(
                fields,
                "private_access_key",
                "Private Access Key",
                "SugarSync API Private Access Key",
                "",
                true,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "access_key_id",
                "Access Key ID",
                "SugarSync API Access Key ID",
                "",
                true,
                false,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "app_id",
                "App ID",
                "SugarSync developer App ID",
                "",
                true,
                false,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "password",
                "Password",
                "Your SugarSync account password",
                "",
                true,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "user",
                "Username / Email",
                "Your SugarSync account email",
                "",
                true,
                false,
                vec![],
                true,
            );
        }
        "iclouddrive" => {
            upsert_visible_field(
                fields,
                "password",
                "Password",
                "Your Apple ID password (2FA prompt supported)",
                "",
                true,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "apple_id",
                "Apple ID",
                "Your Apple ID email address",
                "",
                true,
                false,
                vec![],
                true,
            );
        }
        "drime" => {
            if let Some(pos) = fields.iter().position(|f| {
                f.name.eq_ignore_ascii_case("access_token")
                    || f.name.eq_ignore_ascii_case("api_key")
                    || f.name.eq_ignore_ascii_case("token")
            }) {
                let f = &mut fields[pos];
                f.is_required = true;
                f.is_password = true;
                f.is_advanced = false;
                if f.help.trim().is_empty() {
                    f.help = "Drime API Access Token from your Drime account settings".to_string();
                }
                if pos > 0 {
                    let item = fields.remove(pos);
                    fields.insert(0, item);
                }
            } else {
                upsert_visible_field(
                    fields,
                    "access_token",
                    "API Access Token",
                    "Drime API Access Token from your Drime account settings",
                    "",
                    true,
                    true,
                    vec![],
                    true,
                );
            }
        }
        "filescom" => {
            upsert_visible_field(
                fields,
                "site",
                "Site / Subdomain (Optional)",
                "Your Files.com subdomain or custom domain",
                "",
                false,
                false,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "api_key",
                "API Key",
                "Files.com API Key (provide either API Key OR Username + Password)",
                "",
                false,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "password",
                "Password",
                "Files.com password (required when using Username)",
                "",
                false,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "username",
                "Username",
                "Files.com username (provide either Username + Password OR API Key)",
                "",
                false,
                false,
                vec![],
                true,
            );
        }
        "opendrive" => {
            upsert_visible_field(
                fields,
                "password",
                "Password",
                "OpenDrive account password",
                "",
                true,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "username",
                "Username",
                "OpenDrive account username or email",
                "",
                true,
                false,
                vec![],
                true,
            );
        }
        "quatrix" => {
            upsert_visible_field(
                fields,
                "api_key",
                "API Key",
                "Quatrix API Key from your Maytech Quatrix profile",
                "",
                true,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "host",
                "Host",
                "Quatrix hostname, e.g. yourcompany.quatrix.it",
                "",
                true,
                false,
                vec![],
                true,
            );
        }
        "jottacloud" => {
            upsert_visible_field(
                fields,
                "config_login_token",
                "Personal Login Token",
                "Generate a Personal Login Token in Jottacloud Account Settings -> Security",
                "",
                false,
                true,
                vec![],
                true,
            );
            upsert_visible_field(
                fields,
                "config_type",
                "Authentication Type",
                "Select Standard (Personal Login Token) for personal Jottacloud accounts",
                "standard",
                false,
                false,
                vec![
                    ("standard", "Standard authentication (Personal Login Token)"),
                    ("legacy", "Legacy username & password authentication"),
                    ("telia", "Telia Cloud / white-label authentication"),
                ],
                true,
            );
        }
        "zoho" => {
            upsert_visible_field(
                fields,
                "region",
                "Zoho Region",
                "Zoho data center region for your WorkDrive account",
                "com",
                true,
                false,
                vec![
                    ("com", "United States (zoho.com)"),
                    ("eu", "Europe (zoho.eu)"),
                    ("in", "India (zoho.in)"),
                    ("jp", "Japan (zoho.jp)"),
                    ("com.au", "Australia (zoho.com.au)"),
                    ("com.cn", "China (zoho.com.cn)"),
                ],
                true,
            );
        }
        _ => {}
    }
}

/// Returns `true` strictly for rclone backends that genuinely use local loopback OAuth2 browser
/// authentication (`http://127.0.0.1:53682`). Never misclassifies API-key, credential, or
/// interactive personal-token providers (`drime`, `jottacloud`, `filescom`, `opendrive`, `quatrix`).
pub fn provider_requires_oauth(
    rclone_type: &str,
    auth_kind: &str,
    fields: &[ProviderSchemaField],
) -> bool {
    let id = normalize_rclone_type(rclone_type);
    if id == LOCAL_PROVIDER_ID || is_non_loopback_oauth_provider(&id) {
        return false;
    }
    if is_known_loopback_oauth_provider(&id) {
        return true;
    }
    if auth_kind.eq_ignore_ascii_case("oauth2") {
        return true;
    }
    fields.iter().any(|f| {
        f.name.eq_ignore_ascii_case("token") && is_oauth_json_token_help(&f.help)
    })
}

/// O(1) lookup of whether a provider uses loopback OAuth2, consulting live schema cache when loaded.
pub fn provider_is_oauth_by_id(provider_id: &str) -> bool {
    let (rclone_type, _) = resolve_provider_shortcut(provider_id);
    if rclone_type == LOCAL_PROVIDER_ID || is_non_loopback_oauth_provider(&rclone_type) {
        return false;
    }
    if is_known_loopback_oauth_provider(&rclone_type) {
        return true;
    }
    if let Some(live) = LIVE_PROVIDER_CACHE.read().get(&rclone_type) {
        return provider_requires_oauth(&rclone_type, &live.auth_kind, &live.fields);
    }
    false
}

/// Strips `https://`, `http://`, leading/trailing slashes, and trailing path fragments from bare
/// hostname fields such as `quatrix.host`, `sftp.host`, `ftp.host`, and `smb.host`.
fn normalize_bare_hostname(raw: &str) -> String {
    let mut s = raw.trim();
    if let Some(rest) = s
        .strip_prefix("https://")
        .or_else(|| s.strip_prefix("HTTPS://"))
        .or_else(|| s.strip_prefix("http://"))
        .or_else(|| s.strip_prefix("HTTP://"))
    {
        s = rest;
    }
    s = s.trim_start_matches('/').trim_end_matches('/');
    if let Some((host_part, _)) = s.split_once('/') {
        host_part.trim().to_string()
    } else {
        s.to_string()
    }
}

fn get_non_empty_param<'a>(map: &'a serde_json::Map<String, Value>, key: &str) -> Option<&'a str> {
    map.get(key)
        .and_then(|v| v.as_str())
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
}

/// Authoritative Rust validation and parameter normalization run BEFORE `config/create` / OAuth.
/// Prevents saving broken/empty remotes (e.g., empty Drime token, empty Files.com credentials,
/// empty OpenDrive credentials, or URL-prefixed Quatrix hostnames).
pub fn validate_and_normalize_remote_params(
    provider_type: &str,
    params_json: &str,
    is_oauth_flow: bool,
) -> Result<String, String> {
    let (rclone_type, sub_provider) = resolve_provider_shortcut(provider_type);
    if rclone_type.is_empty() || rclone_type == LOCAL_PROVIDER_ID {
        return Err("Valid cloud storage provider is required".to_string());
    }

    let trimmed_json = params_json.trim();
    let mut map = if trimmed_json.is_empty() || trimmed_json == "{}" {
        serde_json::Map::new()
    } else {
        match serde_json::from_str::<Value>(trimmed_json) {
            Ok(Value::Object(m)) => m,
            _ => return Err("Invalid configuration parameters payload".to_string()),
        }
    };

    // Trim whitespace on non-password scalar identifiers/URLs/tokens
    for key in [
        "provider",
        "vendor",
        "host",
        "url",
        "endpoint",
        "region",
        "username",
        "user",
        "apple_id",
        "app_id",
        "access_key_id",
        "private_access_key",
        "account",
        "site",
        "api_key",
        "access_token",
        "token",
        "client_id",
        "client_secret",
        "config_login_token",
        "config_type",
        "access_grant",
    ] {
        if let Some(val_str) = map.get(key).and_then(|v| v.as_str()).map(|s| s.trim().to_string()) {
            map.insert(key.to_string(), Value::String(val_str));
        }
    }

    // Normalize bare hostname fields (`quatrix.host`, `sftp.host`, `ftp.host`, `smb.host`)
    if matches!(rclone_type.as_str(), "quatrix" | "sftp" | "ftp" | "smb") {
        if let Some(raw_host) = map.get("host").and_then(|v| v.as_str()).map(|s| s.to_string()) {
            let clean_host = normalize_bare_hostname(&raw_host);
            map.insert("host".to_string(), Value::String(clean_host));
        }
    }

    // Provider-specific defaults
    if rclone_type == "zoho" && get_non_empty_param(&map, "region").is_none() {
        map.insert("region".to_string(), Value::String("com".to_string()));
    }
    if rclone_type == "jottacloud" && get_non_empty_param(&map, "config_type").is_none() {
        map.insert(
            "config_type".to_string(),
            Value::String("standard".to_string()),
        );
    }
    if rclone_type == "koofr" && get_non_empty_param(&map, "provider").is_none() {
        let default_koofr = if sub_provider.trim().is_empty() {
            "koofr".to_string()
        } else {
            sub_provider.trim().to_string()
        };
        map.insert("provider".to_string(), Value::String(default_koofr));
    }

    // If caller invoked OAuth flow for a non-loopback provider, fail fast with a clear message
    if is_oauth_flow && is_non_loopback_oauth_provider(&rclone_type) {
        return Err(format!(
            "{} uses credentials/API keys instead of browser OAuth. Fill the required fields and tap Connect.",
            display_name_for_provider(&rclone_type)
        ));
    }

    // Validate provider-specific required parameters
    if !is_oauth_flow {
        match rclone_type.as_str() {
            "koofr" => {
                let koofr_provider = get_non_empty_param(&map, "provider").unwrap_or("koofr");
                if get_non_empty_param(&map, "user").is_none()
                    || get_non_empty_param(&map, "password").is_none()
                {
                    return Err(
                        "Koofr requires your email and a Koofr App Password (Preferences -> Password)."
                            .to_string(),
                    );
                }
                if koofr_provider.eq_ignore_ascii_case("other")
                    && get_non_empty_param(&map, "endpoint").is_none()
                {
                    return Err(
                        "Koofr 'other' provider requires a Server Endpoint URL.".to_string(),
                    );
                }
            }
            "mailru" => {
                if get_non_empty_param(&map, "user").is_none()
                    || get_non_empty_param(&map, "pass").is_none()
                {
                    return Err("Mail.ru Cloud requires both Email/Username and Password.".to_string());
                }
            }
            "sugarsync" => {
                if get_non_empty_param(&map, "user").is_none()
                    || get_non_empty_param(&map, "password").is_none()
                    || get_non_empty_param(&map, "app_id").is_none()
                    || get_non_empty_param(&map, "access_key_id").is_none()
                    || get_non_empty_param(&map, "private_access_key").is_none()
                {
                    return Err(
                        "SugarSync requires Username, Password, App ID, Access Key ID, and Private Access Key."
                            .to_string(),
                    );
                }
            }
            "iclouddrive" => {
                if get_non_empty_param(&map, "apple_id").is_none()
                    || get_non_empty_param(&map, "password").is_none()
                {
                    return Err("iCloud Drive requires both Apple ID and Password.".to_string());
                }
            }
            "drime" => {
                // Determine exact live token field name (`access_token`, `api_key`, or `token`)
                let live_key_name = LIVE_PROVIDER_CACHE
                    .read()
                    .get("drime")
                    .and_then(|live| {
                        live.fields
                            .iter()
                            .find(|f| {
                                f.name.eq_ignore_ascii_case("access_token")
                                    || f.name.eq_ignore_ascii_case("api_key")
                                    || f.name.eq_ignore_ascii_case("token")
                            })
                            .map(|f| f.name.clone())
                    })
                    .unwrap_or_else(|| "access_token".to_string());

                let supplied = get_non_empty_param(&map, &live_key_name)
                    .or_else(|| get_non_empty_param(&map, "access_token"))
                    .or_else(|| get_non_empty_param(&map, "api_key"))
                    .or_else(|| get_non_empty_param(&map, "token"))
                    .map(|s| s.to_string());

                match supplied {
                    Some(tok) => {
                        map.insert(live_key_name, Value::String(tok));
                    }
                    None => {
                        return Err(
                            "Drime requires a valid API Access Token from your Drime account settings."
                                .to_string(),
                        );
                    }
                }
            }
            "filescom" => {
                let has_api_key = get_non_empty_param(&map, "api_key").is_some();
                let has_user = get_non_empty_param(&map, "username").is_some();
                let has_pass = get_non_empty_param(&map, "password").is_some();
                if !has_api_key && !(has_user && has_pass) {
                    return Err(
                        "Files.com requires either an API Key, or both Username and Password."
                            .to_string(),
                    );
                }
            }
            "opendrive" => {
                if get_non_empty_param(&map, "username").is_none()
                    || get_non_empty_param(&map, "password").is_none()
                {
                    return Err("OpenDrive requires both Username and Password.".to_string());
                }
            }
            "quatrix" => {
                let host = get_non_empty_param(&map, "host").unwrap_or("");
                let api_key = get_non_empty_param(&map, "api_key").unwrap_or("");
                if host.is_empty() {
                    return Err(
                        "Quatrix requires a valid Host (for example: yourcompany.quatrix.it)."
                            .to_string(),
                    );
                }
                if !host.contains('.') && !host.eq_ignore_ascii_case("localhost") {
                    return Err(
                        "Quatrix Host must be a valid hostname (for example: yourcompany.quatrix.it)."
                            .to_string(),
                    );
                }
                if api_key.is_empty() {
                    return Err("Quatrix requires an API Key.".to_string());
                }
            }
            "mega" => {
                if get_non_empty_param(&map, "user").is_none()
                    || get_non_empty_param(&map, "pass").is_none()
                {
                    return Err("MEGA requires both Email/Username and Password.".to_string());
                }
            }
            "protondrive" => {
                if get_non_empty_param(&map, "username").is_none()
                    || get_non_empty_param(&map, "password").is_none()
                {
                    return Err("Proton Drive requires both Username and Password.".to_string());
                }
            }
            "b2" => {
                if get_non_empty_param(&map, "account").is_none()
                    || get_non_empty_param(&map, "key").is_none()
                {
                    return Err(
                        "Backblaze B2 requires both Application Key ID and Application Key."
                            .to_string(),
                    );
                }
            }
            "storj" => {
                if get_non_empty_param(&map, "access_grant").is_none() {
                    return Err("Storj requires a serialized Access Grant.".to_string());
                }
            }
            "http" | "webdav" => {
                if get_non_empty_param(&map, "url").is_none() {
                    return Err(format!(
                        "{} requires a valid Server URL.",
                        display_name_for_provider(&rclone_type)
                    ));
                }
            }
            "sftp" | "ftp" | "smb" => {
                if get_non_empty_param(&map, "host").is_none() {
                    return Err(format!(
                        "{} requires a valid Server Host.",
                        display_name_for_provider(&rclone_type)
                    ));
                }
            }
            "pixeldrain" | "gofile" | "fichier" | "filelu" | "linkbox" | "shade" => {
                let has_key = get_non_empty_param(&map, "api_key").is_some()
                    || get_non_empty_param(&map, "token").is_some()
                    || get_non_empty_param(&map, "account_token").is_some()
                    || get_non_empty_param(&map, "key").is_some();
                if !has_key {
                    return Err(format!(
                        "{} requires an API Key or Access Token.",
                        display_name_for_provider(&rclone_type)
                    ));
                }
            }
            "jottacloud" => {
                // Jottacloud supports either pre-filled Personal Login Token or interactive wizard steps.
            }
            _ => {
                // Generic check against live required options from `config/providers`
                let missing_label: Option<String> = LIVE_PROVIDER_CACHE
                    .read()
                    .get(&rclone_type)
                    .and_then(|live| {
                        live.fields.iter().find_map(|f| {
                            if f.is_required
                                && !f.is_advanced
                                && f.default_value.trim().is_empty()
                                && get_non_empty_param(&map, &f.name).is_none()
                            {
                                Some(if f.label.trim().is_empty() {
                                    f.name.clone()
                                } else {
                                    f.label.clone()
                                })
                            } else {
                                None
                            }
                        })
                    });
                if let Some(label) = missing_label {
                    return Err(format!(
                        "{} is required for {}.",
                        label,
                        display_name_for_provider(&rclone_type)
                    ));
                }
            }
        }
    }

    Ok(Value::Object(map).to_string())
}

/// Builds the full backward-compatible `Vec<ProviderInfo>` consumed by `fmGetStateJson()`,
/// ensuring zero empty lists even before `librclone.so` initializes.
pub fn build_provider_info_list() -> Vec<ProviderInfo> {
    let live_cache = LIVE_PROVIDER_CACHE.read();
    let mut out: Vec<ProviderInfo> = Vec::with_capacity(BUILTIN_CATALOG.len() + live_cache.len());
    let mut seen_ids: HashSet<String> = HashSet::with_capacity(BUILTIN_CATALOG.len() + live_cache.len());
    let mut seen_base: HashSet<String> = HashSet::with_capacity(BUILTIN_CATALOG.len());

    for b in BUILTIN_CATALOG {
        seen_ids.insert(b.id.to_ascii_lowercase());
        if b.sub_provider.is_empty() {
            seen_base.insert(b.rclone_type.to_ascii_lowercase());
        }

        let schema_fields = if let Some(live) = live_cache.get(b.rclone_type) {
            live.fields
                .iter()
                .filter(|f| matches_rclone_provider_filter(&f.provider_filter, b.sub_provider))
                .filter(|f| {
                    !f.is_advanced
                        || matches!(
                            f.name.as_str(),
                            "token" | "client_id" | "client_secret" | "endpoint" | "region"
                        )
                })
                .map(|f| {
                    let mut def = f.default_value.clone();
                    if !b.sub_provider.is_empty()
                        && ((b.rclone_type == "s3" && f.name == "provider")
                            || (b.rclone_type == "webdav" && f.name == "vendor"))
                    {
                        def = b.sub_provider.to_string();
                    }
                    ProviderField {
                        name: f.name.clone(),
                        label: f.label.clone(),
                        help: f.help.clone(),
                        required: f.is_required,
                        is_password: f.is_password,
                        default_value: def,
                        advanced: f.is_advanced,
                    }
                })
                .collect()
        } else {
            fallback_fields_for(b.rclone_type, b.sub_provider)
                .into_iter()
                .map(|f| ProviderField {
                    name: f.name,
                    label: f.label,
                    help: f.help,
                    required: f.is_required,
                    is_password: f.is_password,
                    default_value: f.default_value,
                    advanced: f.is_advanced,
                })
                .collect()
        };

        out.push(ProviderInfo {
            id: b.id.to_string(),
            name: b.display_name.to_string(),
            description: b.description.to_string(),
            auth_type: map_auth_kind_to_legacy_type(b.auth_kind).to_string(),
            fields: schema_fields,
        });
    }

    for (live_id, live) in live_cache.iter() {
        if seen_base.contains(live_id) || seen_ids.contains(live_id) {
            continue;
        }
        let fields = live
            .fields
            .iter()
            .filter(|f| {
                !f.is_advanced
                    || matches!(
                        f.name.as_str(),
                        "token" | "client_id" | "client_secret" | "endpoint" | "region"
                    )
            })
            .map(|f| ProviderField {
                name: f.name.clone(),
                label: f.label.clone(),
                help: f.help.clone(),
                required: f.is_required,
                is_password: f.is_password,
                default_value: f.default_value.clone(),
                advanced: f.is_advanced,
            })
            .collect();
        out.push(ProviderInfo {
            id: live_id.clone(),
            name: if !live.description.is_empty() {
                live.description.clone()
            } else {
                humanize_field_label(live_id)
            },
            description: live.description.clone(),
            auth_type: map_auth_kind_to_legacy_type(&live.auth_kind).to_string(),
            fields,
        });
    }

    out
}
