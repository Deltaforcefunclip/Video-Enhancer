# Stage 2 — Google Cloud and Drive authorization setup

This guide prepares the Google Cloud project for the Android-to-Drive bridge. Do not add credentials, tokens, or private keys to Git.

## 1. Confirm the Android application identity

The current Android application ID is:

```text
com.deltaforce.videoenhancer
```

The OAuth Android client must use this exact package name and the SHA-1 fingerprint of the certificate that signs the APK installed on the phone.

## 2. Important signing-certificate requirement

The current GitHub Actions workflow builds a debug APK using the runner's default debug keystore. That keystore is generated on the runner and is not a stable signing identity across clean runners.

Therefore, do not register a guessed SHA-1 fingerprint in Google Cloud yet. Before OAuth can be reliably tested, the project must use one stable signing certificate for the APK distributed through GitHub Actions. The private keystore must be stored as a GitHub Actions secret (for example, a Base64-encoded keystore plus its passwords and alias), never committed to the repository.

The SHA-1 registered in Google Cloud must match the certificate used by the APK installed on the device. If a separate local debug APK is installed, its SHA-1 may be different.

## 3. Create/configure the Google Cloud project

In Google Cloud Console:

1. Create or select a project dedicated to Video Enhancer.
2. Enable **Google Drive API** in APIs & Services → Library.
3. Configure Google Auth Platform / OAuth consent screen:
   - App name: Video Enhancer
   - User support email: your Google account
   - Audience: External (for a personal Google account)
   - While the app is in Testing, add the Google account used on the Android phone as a test user.
   - Add a privacy policy URL before production publication if required by the publishing path.

Do not submit the app for verification during this development stage.

## 4. Create the Android OAuth client

After the stable signing certificate is prepared:

1. Open Google Auth Platform → Clients.
2. Create an OAuth client with application type **Android**.
3. Enter package name `com.deltaforce.videoenhancer`.
4. Enter the SHA-1 fingerprint of the stable APK signing certificate.
5. Save the client.

The Android OAuth client is bound to both package name and signing-certificate SHA-1.

## 5. Scope and authorization design

The app should request Drive permission only when the user starts an upload. Use the narrow `drive.file` scope rather than full Drive access. The Android implementation will use Google Identity Services `AuthorizationClient` for Drive authorization; sign-in identity and Drive authorization are separate flows.

The Colab worker mounts the same Google account's Drive interactively. No service-account private key or backend refresh token is needed for this personal Drive-bridge design.

## 6. Secrets and repository hygiene

Never commit any of these:

- OAuth client secret
- Access token or refresh token
- Service-account JSON/private key
- Android signing keystore
- Keystore password or key password

Only public Android OAuth client metadata may be used by the Android app. Keep signing material in GitHub Actions secrets.

## 7. Completion checklist

- [ ] Google Cloud project created/selected.
- [ ] Google Drive API enabled.
- [ ] OAuth consent screen configured.
- [ ] Android test Google account added.
- [ ] Stable GitHub Actions signing certificate created and stored as GitHub secrets.
- [ ] Android OAuth client created with matching package and SHA-1.
- [ ] Drive authorization tested on the actual installed APK.

Official references:
- Android authorization: https://developer.android.com/identity/authorization
- Google Drive API: https://developers.google.com/drive/api/guides/about-sdk
