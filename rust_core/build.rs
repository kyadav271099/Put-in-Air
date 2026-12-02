fn main() {
    println!("cargo:rustc-cdylib-link-arg=-Wl,-soname,libputair_rust.so");
    println!("cargo:rustc-cdylib-link-arg=-Wl,-z,max-page-size=16384");
    println!("cargo:rustc-cdylib-link-arg=-Wl,-z,common-page-size=16384");
}
