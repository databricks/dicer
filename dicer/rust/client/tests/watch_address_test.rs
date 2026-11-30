use dicer_rust_client::WatchAddress;

#[test]
fn from_address_preserves_address_spelling() {
    // Test plan: Verify that `from_address` keeps any address unchanged, without validating or
    // normalizing it. Verify this by checking that `as_str` and `Display` return the input for
    // direct URIs and a string that is not a valid URI.
    for address in
        ["http://localhost:8080", "HTTPS://Dicer-Assigner.Example.com:8443", " not a URI "]
    {
        let watch_address = WatchAddress::from_address(address);
        assert_eq!(watch_address.as_str(), address);
        assert_eq!(watch_address.to_string(), address);
    }
}

#[test]
fn from_host_port_appends_port_to_ordinary_hostnames() {
    // Test plan: Cover ordinary hostnames and ports with HTTP and HTTPS, preserving the
    // hostname's spelling. URI validation remains the networking layer's responsibility.
    for hostname in ["dicer-assigner.example.com", "localhost", "[2001:DB8::ABCD]", "not a URI"] {
        for port in [80, 443, 8080, 8443, 9999] {
            for (use_tls, scheme) in [(false, "http"), (true, "https")] {
                let address = WatchAddress::from_host_port(hostname, port, use_tls);
                assert_eq!(address.as_str(), format!("{scheme}://{hostname}:{port}"));
            }
        }
    }
}

