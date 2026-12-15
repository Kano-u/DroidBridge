//! Local access-token permissions and the caller identity derived from them. A local token
//! authenticates into a `Caller` that names its permissions; tokenless full callers (local
//! management, tunnel, OAuth) carry `token_id: None` and all permissions. `TokenDirectory` is the
//! shared, atomically replaced view the listener authenticates against and the Runtime queries for
//! Automation owners.

#[cfg(test)]
use crate::MCP_TOOL_NAMES;
use serde::{Deserialize, Deserializer, Serialize, Serializer, de};
use std::sync::{Arc, RwLock};

/// One of the eight MCP tool groups a local token may be granted.
#[derive(Clone, Copy, Debug, Eq, Hash, Ord, PartialEq, PartialOrd)]
pub enum ToolPermission {
    Context,
    Filesystem,
    Command,
    Network,
    Visual,
    Android,
    Automation,
    TaskControl,
}

impl ToolPermission {
    pub const ALL: [Self; 8] = [
        Self::Context,
        Self::Filesystem,
        Self::Command,
        Self::Network,
        Self::Visual,
        Self::Android,
        Self::Automation,
        Self::TaskControl,
    ];

    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Context => "context",
            Self::Filesystem => "filesystem",
            Self::Command => "command",
            Self::Network => "network",
            Self::Visual => "visual",
            Self::Android => "android",
            Self::Automation => "automation",
            Self::TaskControl => "task_control",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|item| item.as_str() == value)
    }

    /// The permission governing one MCP tool name. An unknown tool has none and is denied.
    pub fn for_tool(tool: &str) -> Option<Self> {
        Self::parse(tool)
    }

    fn bit(self) -> u8 {
        1 << Self::ALL
            .into_iter()
            .position(|item| item == self)
            .expect("ToolPermission::ALL holds every variant") as u8
    }
}

impl Serialize for ToolPermission {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.serialize_str(self.as_str())
    }
}

impl<'de> Deserialize<'de> for ToolPermission {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let value = String::deserialize(deserializer)?;
        Self::parse(&value).ok_or_else(|| de::Error::custom("unknown tool permission"))
    }
}

/// A set of tool permissions. An empty set is valid and grants no tools.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct ToolPermissions(u8);

impl ToolPermissions {
    pub const NONE: Self = Self(0);

    pub fn all() -> Self {
        Self::ALL_ITER
            .into_iter()
            .fold(Self::NONE, |set, permission| set.with(permission))
    }

    const ALL_ITER: [ToolPermission; 8] = ToolPermission::ALL;

    pub fn from_permissions(permissions: impl IntoIterator<Item = ToolPermission>) -> Self {
        permissions
            .into_iter()
            .fold(Self::NONE, |set, permission| set.with(permission))
    }

    pub fn with(self, permission: ToolPermission) -> Self {
        Self(self.0 | permission.bit())
    }

    pub fn contains(self, permission: ToolPermission) -> bool {
        self.0 & permission.bit() != 0
    }

    /// Whether this set grants every permission in `required`.
    pub fn contains_all(self, required: Self) -> bool {
        self.0 & required.0 == required.0
    }

    pub fn is_empty(self) -> bool {
        self.0 == 0
    }

    pub fn iter(self) -> impl Iterator<Item = ToolPermission> {
        ToolPermission::ALL
            .into_iter()
            .filter(move |permission| self.contains(*permission))
    }

    pub fn is_valid_wire_names(names: &[String]) -> bool {
        let mut seen = Self::NONE;
        for name in names {
            let Some(permission) = ToolPermission::parse(name) else {
                return false;
            };
            if seen.contains(permission) {
                return false;
            }
            seen = seen.with(permission);
        }
        true
    }

    pub fn from_wire_names(names: &[String]) -> Option<Self> {
        if !Self::is_valid_wire_names(names) {
            return None;
        }
        Some(Self::from_permissions(
            names
                .iter()
                .filter_map(|name| ToolPermission::parse(name)),
        ))
    }

    pub fn wire_names(self) -> Vec<&'static str> {
        self.iter().map(ToolPermission::as_str).collect()
    }
}

impl Serialize for ToolPermissions {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        self.wire_names().serialize(serializer)
    }
}

impl<'de> Deserialize<'de> for ToolPermissions {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let names = Vec::<String>::deserialize(deserializer)?;
        Self::from_wire_names(&names)
            .ok_or_else(|| de::Error::custom("unknown or duplicate tool permission"))
    }
}

/// Who submitted a public request. Local tokens carry their id and current permissions; local
/// management, the tunnel and OAuth carry no token id and all permissions.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Caller {
    pub token_id: Option<String>,
    pub permissions: ToolPermissions,
}

impl Caller {
    pub fn full() -> Self {
        Self {
            token_id: None,
            permissions: ToolPermissions::all(),
        }
    }

    pub fn local_token(token_id: String, permissions: ToolPermissions) -> Self {
        Self {
            token_id: Some(token_id),
            permissions,
        }
    }

    pub fn is_full(&self) -> bool {
        self.token_id.is_none()
    }
}

/// One configured local token, including the secret because the directory authenticates bearers.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct TokenEntry {
    pub id: String,
    pub name: String,
    pub enabled: bool,
    pub permissions: ToolPermissions,
    pub token: String,
}

/// What the Runtime knows about an Automation owner token at one instant.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OwnerAccess {
    Active(ToolPermissions),
    Disabled,
    Missing,
}

/// Read-only view of current owner-token permissions used by the Automation engine. It never
/// exposes token secrets.
pub trait TokenAccess: Send + Sync {
    fn owner_access(&self, token_id: &str) -> OwnerAccess;
}

/// Every owner is active with all permissions. Used by hosts with no local token directory.
#[derive(Clone, Copy, Debug, Default)]
pub struct FullTokenAccess;

impl TokenAccess for FullTokenAccess {
    fn owner_access(&self, _token_id: &str) -> OwnerAccess {
        OwnerAccess::Active(ToolPermissions::all())
    }
}

/// Legacy records migrated without an owner token id carry the empty sentinel and are Missing.
pub fn owner_access_for(access: &dyn TokenAccess, owner_token_id: &str) -> OwnerAccess {
    if owner_token_id.is_empty() {
        OwnerAccess::Missing
    } else {
        access.owner_access(owner_token_id)
    }
}

/// The one tool-group permission an Automation Call step needs before it may submit.
pub fn required_call_permission(
    call: &contract::AutomationCompatibleCall,
) -> ToolPermission {
    match call {
        contract::AutomationCompatibleCall::Filesystem { .. } => ToolPermission::Filesystem,
        contract::AutomationCompatibleCall::Command { .. } => ToolPermission::Command,
        contract::AutomationCompatibleCall::Network { .. } => ToolPermission::Network,
        contract::AutomationCompatibleCall::Visual { .. } => ToolPermission::Visual,
        contract::AutomationCompatibleCall::Android { .. } => ToolPermission::Android,
    }
}

/// The shared, atomically replaced set of local access tokens.
#[derive(Clone, Default)]
pub struct TokenDirectory {
    entries: Arc<RwLock<Vec<TokenEntry>>>,
}

impl TokenDirectory {
    pub fn new(entries: Vec<TokenEntry>) -> Self {
        Self {
            entries: Arc::new(RwLock::new(entries)),
        }
    }

    /// Replaces the whole directory, so the next request and Automation step see the new tokens.
    pub fn replace(&self, entries: Vec<TokenEntry>) {
        if let Ok(mut guard) = self.entries.write() {
            *guard = entries;
        }
    }

    /// Matches a bearer secret against enabled local tokens.
    pub fn authenticate(&self, presented: &str) -> Option<Caller> {
        let entries = self.entries.read().ok()?;
        let matched = entries
            .iter()
            .find(|entry| entry.enabled && constant_time_eq(entry.token.as_bytes(), presented.as_bytes()))?;
        Some(Caller::local_token(matched.id.clone(), matched.permissions))
    }

    /// The current owner access of a token id. A deleted token is `Missing`; a disabled one is
    /// `Disabled`.
    pub fn owner_access_of(&self, token_id: &str) -> OwnerAccess {
        let Ok(entries) = self.entries.read() else {
            return OwnerAccess::Missing;
        };
        match entries.iter().find(|entry| entry.id == token_id) {
            Some(entry) if entry.enabled => OwnerAccess::Active(entry.permissions),
            Some(_) => OwnerAccess::Disabled,
            None => OwnerAccess::Missing,
        }
    }
}

impl TokenAccess for TokenDirectory {
    fn owner_access(&self, token_id: &str) -> OwnerAccess {
        self.owner_access_of(token_id)
    }
}

impl TokenAccess for Arc<TokenDirectory> {
    fn owner_access(&self, token_id: &str) -> OwnerAccess {
        self.as_ref().owner_access_of(token_id)
    }
}

fn constant_time_eq(left: &[u8], right: &[u8]) -> bool {
    if left.len() != right.len() {
        return false;
    }
    left.iter()
        .zip(right)
        .fold(0_u8, |difference, (a, b)| difference | (a ^ b))
        == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_mcp_tool_has_a_permission_and_vice_versa() {
        let mut mapped = Vec::new();
        for name in MCP_TOOL_NAMES {
            let permission = ToolPermission::for_tool(name)
                .unwrap_or_else(|| panic!("MCP tool {name} has no tool permission mapping"));
            assert_eq!(permission.as_str(), name);
            assert!(!mapped.contains(&permission));
            mapped.push(permission);
        }
        assert_eq!(mapped.len(), ToolPermission::ALL.len());
        for permission in ToolPermission::ALL {
            assert!(MCP_TOOL_NAMES.contains(&permission.as_str()));
        }
        assert_eq!(ToolPermission::for_tool("not_a_tool"), None);
    }

    #[test]
    fn permission_sets_round_trip_wire_names() {
        let all = ToolPermissions::all();
        assert_eq!(all.wire_names(), MCP_TOOL_NAMES.to_vec());
        let round: ToolPermissions = serde_json::from_value(serde_json::to_value(all).unwrap()).unwrap();
        assert_eq!(round, all);
        let empty: ToolPermissions = serde_json::from_value(serde_json::json!([])).unwrap();
        assert!(empty.is_empty());
        assert_eq!(serde_json::to_value(empty).unwrap(), serde_json::json!([]));
        assert!(
            serde_json::from_value::<ToolPermissions>(serde_json::json!(["unknown"])).is_err()
        );
        assert!(
            serde_json::from_value::<ToolPermissions>(serde_json::json!(["visual", "visual"]))
                .is_err()
        );
        let partial = ToolPermissions::from_permissions([ToolPermission::Context, ToolPermission::Visual]);
        assert!(partial.contains(ToolPermission::Context));
        assert!(!partial.contains(ToolPermission::Command));
        assert!(all.contains_all(partial));
    }

    #[test]
    fn directory_matches_only_enabled_tokens_and_reports_owner_access() {
        let secret = "tXw1sO3n6b2WqQm9J0gKf8yVhZcR4dLpA7eNuTiYkMs";
        let other = "Q2Vk5Yv0nLm8sX1rT4aZ7uB3cW6eH9jK2pF5gD8iM0o";
        let permissions = ToolPermissions::from_permissions([ToolPermission::Context]);
        let directory = TokenDirectory::new(vec![
            TokenEntry {
                id: "a".to_owned(),
                name: "A".to_owned(),
                enabled: true,
                permissions,
                token: secret.to_owned(),
            },
            TokenEntry {
                id: "b".to_owned(),
                name: "B".to_owned(),
                enabled: false,
                permissions: ToolPermissions::all(),
                token: other.to_owned(),
            },
        ]);
        assert_eq!(
            directory.authenticate(secret),
            Some(Caller::local_token("a".to_owned(), permissions))
        );
        assert_eq!(directory.authenticate(other), None);
        assert_eq!(directory.authenticate("wrong"), None);
        assert_eq!(directory.owner_access_of("a"), OwnerAccess::Active(permissions));
        assert_eq!(directory.owner_access_of("b"), OwnerAccess::Disabled);
        assert_eq!(directory.owner_access_of("gone"), OwnerAccess::Missing);
        assert_eq!(Caller::full().token_id, None);
        assert!(Caller::full().permissions.contains_all(ToolPermissions::all()));
    }

    #[test]
    fn directory_replacement_is_visible_to_the_next_lookup() {
        let secret = "tXw1sO3n6b2WqQm9J0gKf8yVhZcR4dLpA7eNuTiYkMs";
        let directory = TokenDirectory::new(vec![TokenEntry {
            id: "a".to_owned(),
            name: "A".to_owned(),
            enabled: true,
            permissions: ToolPermissions::all(),
            token: secret.to_owned(),
        }]);
        assert_eq!(
            directory.authenticate(secret),
            Some(Caller::local_token("a".to_owned(), ToolPermissions::all()))
        );

        let narrowed = ToolPermissions::from_permissions([ToolPermission::Context]);
        directory.replace(vec![TokenEntry {
            id: "a".to_owned(),
            name: "A".to_owned(),
            enabled: true,
            permissions: narrowed,
            token: secret.to_owned(),
        }]);
        assert_eq!(
            directory.authenticate(secret),
            Some(Caller::local_token("a".to_owned(), narrowed))
        );
        assert_eq!(
            directory.owner_access_of("a"),
            OwnerAccess::Active(narrowed)
        );

        directory.replace(Vec::new());
        assert_eq!(directory.authenticate(secret), None);
        assert_eq!(directory.owner_access_of("a"), OwnerAccess::Missing);
    }
}
