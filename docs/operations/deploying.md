# Deploying a self-hosted instance

Deploy only to Supabase and Firebase projects that you own or administer. The setup process is described in [Self-hosting](../self-hosting.md).

Before deployment:

- Review the migrations and function changes in the release.
- Confirm public sign-up is disabled and administrator access uses strong multi-factor authentication.
- Store database and FCM credentials in the provider's secret store.
- Set the admin origin to the exact HTTPS origin used by the panel.
- Confirm the relay health endpoint and admin integration checks succeed.

After deployment, issue setup invitations, enroll phones, pair them in person, and approve the route. Keep credentials and setup links private. Follow the provider's documented migration and rollback process for your own project; do not edit an already applied migration.

## Authentication and staging checks

Configure an asymmetric signing key and verify the published .well-known/jwks.json endpoint, key rotation, multi-factor enforcement, and a short admin session lifetime. The hosted verification script can check an explicitly allowlisted staging project; run it there before relying on a new deployment.
