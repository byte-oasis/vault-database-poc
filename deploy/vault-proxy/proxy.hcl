# Vault Proxy: logs in with AppRole, keeps its token renewed, and forwards the app's Vault
# requests using that token. The app holds no secret ID and no token.
# Check option names against the Vault version you run (vault proxy, 1.14+).

pid_file = "/run/vault-proxy/proxy.pid"

vault {
  address = "https://<vault-host>:8200"
  ca_cert = "/etc/pki/tls/certs/ca-bundle.crt"
}

auto_auth {
  method "approle" {
    mount_path = "auth/approle"
    namespace  = "<project-namespace>"
    config = {
      role_id_file_path                   = "/opt/vault-proxy/auth/role_id"
      secret_id_file_path                 = "/opt/vault-proxy/auth/wrapped_secret_id"
      secret_id_response_wrapping_path    = "auth/approle/role/<approle-name>/secret-id"
      remove_secret_id_file_after_reading = true
    }
  }

  # Used by Ansible to confirm login succeeded. Readable only by the proxy user.
  sink "file" {
    config = {
      path = "/opt/vault-proxy/secrets/vault-token"
      mode = 0600
    }
  }
}

api_proxy {
  # "force": ignore whatever token the client sends and use the auto-auth token.
  use_auto_auth_token = "force"
}

# Loopback only. Any local process can use this listener, so the AppRole policy must stay
# limited to the one static-creds path.
listener "tcp" {
  address     = "127.0.0.1:8100"
  tls_disable = true
}
