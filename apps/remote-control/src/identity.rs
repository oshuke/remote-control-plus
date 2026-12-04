pub const PRODUCT_NAME: &str = "Remote Control Plus";
pub const EXECUTABLE_NAME: &str = "remote-control-plus.exe";
pub const DATA_DIR_NAME: &str = "remote-control-plus";
pub const SERVICE_NAME: &str = "remote-control-plus";
pub const NODE_PIPE: &str = r"\\.\pipe\remote-control-plus-node";
pub const SERVICE_PIPE: &str = r"\\.\pipe\remote-control-plus-svc";

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_identity_is_distinct_from_original_product() {
        assert_eq!(PRODUCT_NAME, "Remote Control Plus");
        assert_eq!(EXECUTABLE_NAME, "remote-control-plus.exe");
        assert_eq!(DATA_DIR_NAME, "remote-control-plus");
        assert_eq!(SERVICE_NAME, "remote-control-plus");
        assert_eq!(NODE_PIPE, r"\\.\pipe\remote-control-plus-node");
        assert_eq!(SERVICE_PIPE, r"\\.\pipe\remote-control-plus-svc");
    }

    #[test]
    fn windows_default_data_directory_uses_the_plus_identity() {
        assert_eq!(crate::net::default_key_path().parent().unwrap().file_name().unwrap(), DATA_DIR_NAME);
    }
}
