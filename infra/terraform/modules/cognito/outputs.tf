output "public_config" {
  value = {
    issuer_uri = "https://${aws_cognito_user_pool.verification.endpoint}"
    client_id  = aws_cognito_user_pool_client.browser.id
  }
}
