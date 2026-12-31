import 'dart:convert';

import 'account_store.dart';
import 'crypto_contract.dart';

/// Export/import formats. Pure Dart format encode/decode + validation only:
/// the actual passphrase KDF and AES-GCM encryption run natively (see
/// crypto_contract.dart); Dart builds/parses the envelope around the
/// ciphertext bytes it is handed.
///
/// Two very different exports, kept separate on purpose:
/// - Metadata export: account labels/ids/tags only. Safe to share; import
///   actively REJECTS payloads containing secret-looking keys.
/// - Credentials export: an encrypted envelope. Without the passphrase it
///   is opaque ciphertext; the format is self-describing (version + KDF
///   params) so future versions can still read it.

class ExportImportException implements Exception {
  ExportImportException(this.message);
  final String message;
  @override
  String toString() => 'ExportImportException: $message';
}

// --- Passphrase policy ------------------------------------------------------

class PassphrasePolicyResult {
  const PassphrasePolicyResult({
    required this.valid,
    required this.errors,
    required this.warnings,
  });
  final bool valid;
  final List<String> errors;
  final List<String> warnings;
}

const int minPassphraseLength = 12;

/// Hard rule: at least [minPassphraseLength] characters, not a single
/// repeated character. Character-class variety is a warning, not a hard
/// failure — a long passphrase of words is fine.
PassphrasePolicyResult validatePassphrase(String passphrase) {
  final errors = <String>[];
  final warnings = <String>[];
  if (passphrase.length < minPassphraseLength) {
    errors.add('passphrase must be at least $minPassphraseLength characters');
  }
  if (passphrase.isNotEmpty && passphrase.split('').toSet().length == 1) {
    errors.add('passphrase must not be a single repeated character');
  }
  final classes = [
    RegExp(r'[a-z]'),
    RegExp(r'[A-Z]'),
    RegExp(r'[0-9]'),
    RegExp(r'[^A-Za-z0-9]'),
  ].where((re) => re.hasMatch(passphrase)).length;
  if (classes < 3 && passphrase.length < 20) {
    warnings.add('consider mixing cases/digits/symbols, or use 20+ characters');
  }
  return PassphrasePolicyResult(
    valid: errors.isEmpty,
    errors: errors,
    warnings: warnings,
  );
}

// --- Metadata export/import -------------------------------------------------

const Set<String> _secretKeys = {
  'token',
  'apitoken',
  'api_token',
  'cookie',
  'cookies',
  'password',
  'secret',
  'value',
  'authorization',
  'session',
  'credential',
  'credentials',
  'privatekey',
  'private_key',
};

void _rejectSecretKeys(Object? node, String path) {
  if (node is Map) {
    for (final entry in node.entries) {
      final key = entry.key.toString().toLowerCase();
      if (_secretKeys.contains(key)) {
        throw ExportImportException(
          'metadata payload contains secret-looking key "$key" at $path; '
          'use the encrypted credentials export instead',
        );
      }
      _rejectSecretKeys(entry.value, '$path.$key');
    }
  } else if (node is List) {
    for (var i = 0; i < node.length; i++) {
      _rejectSecretKeys(node[i], '$path[$i]');
    }
  }
}

String exportMetadata(List<Account> accounts, {DateTime? exportedAt}) {
  final payload = {
    CryptoContract.fieldFormat: CryptoContract.metadataFormat,
    CryptoContract.fieldVersion: CryptoContract.envelopeVersion,
    'exportedAt': (exportedAt ?? DateTime.now()).toUtc().toIso8601String(),
    'accounts': accounts.map((a) => a.toJson()).toList(),
  };
  _rejectSecretKeys(payload, r'$');
  return const JsonEncoder.withIndent('  ').convert(payload);
}

/// Validates format/version, rejects secret keys and duplicate ids.
/// Login states are downgraded by [Account.fromJson] (never import a
/// claimed live login).
List<Account> importMetadata(String source) {
  Object? decoded;
  try {
    decoded = jsonDecode(source);
  } on FormatException catch (e) {
    throw ExportImportException(
      'metadata import is not valid JSON: ${e.message}',
    );
  }
  if (decoded is! Map) {
    throw ExportImportException('metadata import must be a JSON object');
  }
  final map = decoded.cast<String, Object?>();
  if (map[CryptoContract.fieldFormat] != CryptoContract.metadataFormat) {
    throw ExportImportException(
      'unexpected format "${map[CryptoContract.fieldFormat]}", '
      'expected ${CryptoContract.metadataFormat}',
    );
  }
  if (map[CryptoContract.fieldVersion] != CryptoContract.envelopeVersion) {
    throw ExportImportException(
      'unsupported metadata version ${map[CryptoContract.fieldVersion]}',
    );
  }
  _rejectSecretKeys(map, r'$');
  final rawAccounts = map['accounts'];
  if (rawAccounts is! List) {
    throw ExportImportException('metadata import has no accounts list');
  }
  final accounts = <Account>[];
  final ids = <String>{};
  for (final entry in rawAccounts) {
    if (entry is! Map) {
      throw ExportImportException('account entry is not an object');
    }
    final Account account;
    try {
      account = Account.fromJson(entry.cast<String, Object?>());
    } on FormatException catch (e) {
      throw ExportImportException('invalid account entry: ${e.message}');
    }
    if (!ids.add(account.id)) {
      throw ExportImportException(
        'duplicate account id in import: ${account.id}',
      );
    }
    accounts.add(account);
  }
  return accounts;
}

// --- Encrypted credentials envelope -----------------------------------------

class CredentialsEnvelope {
  const CredentialsEnvelope({
    required this.version,
    required this.kdfAlgorithm,
    required this.kdfIterations,
    required this.saltB64,
    required this.cipherAlgorithm,
    required this.nonceB64,
    required this.ciphertextB64,
  });

  final int version;
  final String kdfAlgorithm;
  final int kdfIterations;
  final String saltB64;
  final String cipherAlgorithm;
  final String nonceB64;
  final String ciphertextB64;

  List<int> get saltBytes => base64Decode(saltB64);
  List<int> get nonceBytes => base64Decode(nonceB64);
  List<int> get ciphertextBytes => base64Decode(ciphertextB64);

  Map<String, Object?> toJson() => {
    CryptoContract.fieldFormat: CryptoContract.credentialsFormat,
    CryptoContract.fieldVersion: version,
    CryptoContract.fieldKdf: {
      CryptoContract.fieldKdfAlgorithm: kdfAlgorithm,
      CryptoContract.fieldKdfIterations: kdfIterations,
      CryptoContract.fieldKdfSalt: saltB64,
    },
    CryptoContract.fieldCipher: {
      CryptoContract.fieldCipherAlgorithm: cipherAlgorithm,
      CryptoContract.fieldCipherNonce: nonceB64,
    },
    CryptoContract.fieldCiphertext: ciphertextB64,
  };

  String encode() => const JsonEncoder.withIndent('  ').convert(toJson());

  @override
  String toString() =>
      'CredentialsEnvelope(version: $version, kdf: $kdfAlgorithm/'
      '$kdfIterations, cipher: $cipherAlgorithm, '
      'ciphertext: <${ciphertextB64.length} b64 chars>)';
}

/// Build an envelope around ciphertext produced by the native encryptor.
/// [passphrase] is only checked against policy here — it is never stored
/// in, or derivable from, the envelope.
CredentialsEnvelope buildCredentialsEnvelope({
  required List<int> ciphertext,
  required List<int> salt,
  required List<int> nonce,
  required String passphrase,
  int kdfIterations = CryptoContract.defaultKdfIterations,
}) {
  final policy = validatePassphrase(passphrase);
  if (!policy.valid) {
    throw ExportImportException(
      'passphrase rejected: ${policy.errors.join('; ')}',
    );
  }
  if (ciphertext.isEmpty) {
    throw ExportImportException('ciphertext must not be empty');
  }
  if (salt.length < CryptoContract.saltBytes) {
    throw ExportImportException(
      'salt must be at least ${CryptoContract.saltBytes} bytes',
    );
  }
  if (nonce.length != CryptoContract.nonceBytes) {
    throw ExportImportException(
      'nonce must be exactly ${CryptoContract.nonceBytes} bytes for '
      '${CryptoContract.cipherAlgorithm}',
    );
  }
  if (kdfIterations < CryptoContract.minKdfIterations) {
    throw ExportImportException(
      'kdf iterations $kdfIterations below minimum '
      '${CryptoContract.minKdfIterations}',
    );
  }
  return CredentialsEnvelope(
    version: CryptoContract.envelopeVersion,
    kdfAlgorithm: CryptoContract.kdfAlgorithm,
    kdfIterations: kdfIterations,
    saltB64: base64Encode(salt),
    cipherAlgorithm: CryptoContract.cipherAlgorithm,
    nonceB64: base64Encode(nonce),
    ciphertextB64: base64Encode(ciphertext),
  );
}

/// Parse + fully validate an envelope before handing it to the native
/// decryptor. Any structural problem throws [ExportImportException];
/// there is no lenient/best-effort mode for credential material.
CredentialsEnvelope decodeCredentialsEnvelope(String source) {
  Object? decoded;
  try {
    decoded = jsonDecode(source);
  } on FormatException catch (e) {
    throw ExportImportException(
      'credentials envelope is not valid JSON: ${e.message}',
    );
  }
  if (decoded is! Map) {
    throw ExportImportException('credentials envelope must be a JSON object');
  }
  final map = decoded.cast<String, Object?>();
  if (map[CryptoContract.fieldFormat] != CryptoContract.credentialsFormat) {
    throw ExportImportException(
      'unexpected format "${map[CryptoContract.fieldFormat]}", '
      'expected ${CryptoContract.credentialsFormat}',
    );
  }
  final version = map[CryptoContract.fieldVersion];
  if (version != CryptoContract.envelopeVersion) {
    throw ExportImportException('unsupported envelope version $version');
  }
  final kdf = map[CryptoContract.fieldKdf];
  final cipher = map[CryptoContract.fieldCipher];
  if (kdf is! Map || cipher is! Map) {
    throw ExportImportException('envelope is missing kdf/cipher blocks');
  }
  final kdfMap = kdf.cast<String, Object?>();
  final cipherMap = cipher.cast<String, Object?>();
  final kdfAlgorithm = kdfMap[CryptoContract.fieldKdfAlgorithm];
  final iterations = kdfMap[CryptoContract.fieldKdfIterations];
  final saltB64 = kdfMap[CryptoContract.fieldKdfSalt];
  final cipherAlgorithm = cipherMap[CryptoContract.fieldCipherAlgorithm];
  final nonceB64 = cipherMap[CryptoContract.fieldCipherNonce];
  final ciphertextB64 = map[CryptoContract.fieldCiphertext];
  if (kdfAlgorithm != CryptoContract.kdfAlgorithm) {
    throw ExportImportException('unsupported kdf algorithm "$kdfAlgorithm"');
  }
  if (cipherAlgorithm != CryptoContract.cipherAlgorithm) {
    throw ExportImportException(
      'unsupported cipher algorithm "$cipherAlgorithm"',
    );
  }
  if (iterations is! int || iterations < CryptoContract.minKdfIterations) {
    throw ExportImportException(
      'kdf iterations missing or below minimum '
      '${CryptoContract.minKdfIterations}',
    );
  }
  List<int> decodeField(Object? value, String name) {
    if (value is! String || value.isEmpty) {
      throw ExportImportException('envelope field "$name" missing');
    }
    try {
      return base64Decode(value);
    } on FormatException {
      throw ExportImportException('envelope field "$name" is not valid base64');
    }
  }

  final salt = decodeField(saltB64, CryptoContract.fieldKdfSalt);
  final nonce = decodeField(nonceB64, CryptoContract.fieldCipherNonce);
  final ciphertext = decodeField(ciphertextB64, CryptoContract.fieldCiphertext);
  if (salt.length < CryptoContract.saltBytes) {
    throw ExportImportException('envelope salt too short');
  }
  if (nonce.length != CryptoContract.nonceBytes) {
    throw ExportImportException('envelope nonce has wrong length');
  }
  if (ciphertext.isEmpty) {
    throw ExportImportException('envelope ciphertext is empty');
  }
  return CredentialsEnvelope(
    version: version as int,
    kdfAlgorithm: kdfAlgorithm as String,
    kdfIterations: iterations,
    saltB64: saltB64 as String,
    cipherAlgorithm: cipherAlgorithm as String,
    nonceB64: nonceB64 as String,
    ciphertextB64: ciphertextB64 as String,
  );
}
