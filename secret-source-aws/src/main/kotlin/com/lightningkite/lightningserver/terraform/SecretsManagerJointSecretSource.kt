package com.lightningkite.lightningserver.terraform

import com.lightningkite.services.terraform.TerraformNeed
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.secretsmanager.model.*
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest.builder
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException
import software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException

/**
 * A secret source that reads and writes secrets to AWS Secrets Manager.
 *
 * This implementation provides integration with AWS Secrets Manager for storing sensitive
 * configuration values like API keys, database credentials, and other secrets. Secrets are
 * stored as JSON-serialized values and are namespaced with a configurable ID prefix.
 *
 * **Usage:**
 * ```kotlin
 * val secretSource = SecretsManagerSecretSource(profile = "my-aws-profile", idPrefix = "myapp", region = Region.US_EAST_1)
 * val dbPassword = secretSource.fetch(TerraformNeed("db-password", String.serializer()))?.value
 * ```
 *
 * **Secret naming:** Secrets are stored with the pattern `{idPrefix}/{name}`, for example:
 * - idPrefix: "prod-api"
 * - name: "database-password"
 * - Actual AWS secret ID: "prod-api/database-password"
 *
 * **Operations:**
 * - [getBoxed]: Retrieves a secret, returns null if the secret does not exist
 * - [set]: Creates or updates a secret (automatically detects if secret exists)
 *
 * **Error handling:**
 * - Returns null when secret doesn't exist ([ResourceNotFoundException])
 * - Throws [SecretsManagerSecretException] for other AWS Secrets Manager failures
 *
 * @param idPrefix The prefix to prepend to all secret names (typically environment or application name)
 * @param region The AWS region where secrets are stored
 *
 * @see PopulatableSecretSource
 * @see TerraformNeed
 */
public class SecretsManagerJointSecretSource(
    public val profile: String,
    private val secretName: String,
    region: Region
) :
    PopulatableSecretSource {

    private companion object {
        init {
            quietAwsSdkLogging()
        }
    }

    private val json = Json
    private val client = SecretsManagerClient.builder()
        .credentialsProvider(ProfileCredentialsProvider.create(profile))
        .region(region)
        .build()

    override val name: String = "AWS Secrets Manager (joint)"

    override fun <T> getBoxed(need: TerraformNeed<T>): Stored<T>? {
        return try {
            val response = client.getSecretValue(
                builder()
                    .secretId(secretName)
                    .build()
            )
            json.decodeFromString<Map<String, String>>(
                MapSerializer(String.serializer(), String.serializer()),
                response.secretString()
            )
        } catch (e: ResourceNotFoundException) {
            mapOf<String, String>()
        } catch (e: SecretsManagerException) {
            throw SecretsManagerSecretException("Attempt to retrieve secret failed", e)
        }[need.name]?.let {
            Stored(json.decodeFromString(need.serializer, it))
        }
    }

    override fun <T> set(need: TerraformNeed<T>, value: T) {
        val newEntry = mapOf(need.name to json.encodeToString(need.serializer, value))
        try {
            val existingRaw = client.getSecretValue(
                GetSecretValueRequest.builder()
                    .secretId(secretName)
                    .build()
            ).secretString()
            val existing = json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), existingRaw)
            val newMap = existing + newEntry
            client.updateSecret(
                UpdateSecretRequest.builder()
                    .secretId(secretName)
                    .secretString(json.encodeToString(newMap))
                    .build()
            )
        } catch (e: ResourceNotFoundException) {
            client.createSecret(
                CreateSecretRequest.builder()
                    .name(secretName)
                    .secretString(json.encodeToString(newEntry))
                    .build()
            )
        } catch (e: SecretsManagerException) {
            throw SecretsManagerSecretException("Attempt to retrieve secret failed", e)
        }
    }
}
