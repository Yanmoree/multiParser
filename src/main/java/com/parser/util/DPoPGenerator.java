package com.parser.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.UUID;

/**
 * Генератор DPoP (Demonstrating Proof of Possession) токенов для Mercari API
 * DPoP - это JWT токен с подписью ES256 (ECDSA с P-256 и SHA-256)
 */
public class DPoPGenerator {
    private static final Logger logger = LoggerFactory.getLogger(DPoPGenerator.class);
    
    // Кэшированная пара ключей (генерируется один раз)
    private static KeyPair cachedKeyPair = null;
    private static String cachedJwkJson = null;
    
    /**
     * Генерация DPoP токена для указанного URL и метода
     * @param httpMethod HTTP метод (POST, GET и т.д.)
     * @param httpUri URL запроса
     * @return DPoP токен (JWT)
     */
    public static String generateDPoP(String httpMethod, String httpUri) {
        try {
            // Получаем или генерируем пару ключей
            KeyPair keyPair = getOrCreateKeyPair();
            ECPublicKey publicKey = (ECPublicKey) keyPair.getPublic();
            ECPrivateKey privateKey = (ECPrivateKey) keyPair.getPrivate();
            
            // Создаём JWK (JSON Web Key) из публичного ключа
            String jwkJson = getOrCreateJwk(publicKey);
            
            // Создаём header
            String header = String.format(
                "{\"typ\":\"dpop+jwt\",\"alg\":\"ES256\",\"jwk\":%s}",
                jwkJson
            );
            
            // Создаём payload
            long iat = System.currentTimeMillis() / 1000;
            String jti = UUID.randomUUID().toString();
            String uuid = UUID.randomUUID().toString();
            
            String payload = String.format(
                "{\"iat\":%d,\"jti\":\"%s\",\"htu\":\"%s\",\"htm\":\"%s\",\"uuid\":\"%s\"}",
                iat, jti, httpUri, httpMethod, uuid
            );
            
            // Base64url кодируем header и payload
            String encodedHeader = base64UrlEncode(header.getBytes(StandardCharsets.UTF_8));
            String encodedPayload = base64UrlEncode(payload.getBytes(StandardCharsets.UTF_8));
            
            // Создаём подпись
            String signingInput = encodedHeader + "." + encodedPayload;
            byte[] signature = signES256(signingInput.getBytes(StandardCharsets.UTF_8), privateKey);
            String encodedSignature = base64UrlEncode(signature);
            
            // Собираем JWT
            String dpopToken = signingInput + "." + encodedSignature;
            
            logger.debug("Generated DPoP token for {} {} (length: {})", httpMethod, httpUri, dpopToken.length());
            return dpopToken;
            
        } catch (Exception e) {
            logger.error("Error generating DPoP token: {}", e.getMessage(), e);
            return null;
        }
    }
    
    /**
     * Получение или создание пары ключей EC P-256
     */
    private static synchronized KeyPair getOrCreateKeyPair() throws Exception {
        if (cachedKeyPair == null) {
            KeyPairGenerator keyGen = KeyPairGenerator.getInstance("EC");
            keyGen.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
            cachedKeyPair = keyGen.generateKeyPair();
            cachedJwkJson = null; // Сбрасываем кэш JWK
            logger.info("Generated new EC P-256 key pair for DPoP");
        }
        return cachedKeyPair;
    }
    
    /**
     * Получение или создание JWK JSON из публичного ключа
     */
    private static synchronized String getOrCreateJwk(ECPublicKey publicKey) {
        if (cachedJwkJson == null) {
            // Получаем координаты X и Y публичного ключа
            byte[] xBytes = publicKey.getW().getAffineX().toByteArray();
            byte[] yBytes = publicKey.getW().getAffineY().toByteArray();
            
            // Убираем лидирующий нулевой байт если есть (для положительных чисел)
            xBytes = trimLeadingZeros(xBytes, 32);
            yBytes = trimLeadingZeros(yBytes, 32);
            
            String x = base64UrlEncode(xBytes);
            String y = base64UrlEncode(yBytes);
            
            cachedJwkJson = String.format(
                "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"%s\",\"y\":\"%s\"}",
                x, y
            );
            
            logger.debug("Created JWK: {}", cachedJwkJson);
        }
        return cachedJwkJson;
    }
    
    /**
     * Подпись данных с помощью ES256 (ECDSA с SHA-256)
     */
    private static byte[] signES256(byte[] data, ECPrivateKey privateKey) throws Exception {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(privateKey);
        signature.update(data);
        byte[] derSignature = signature.sign();
        
        // Конвертируем DER формат в raw R||S формат (64 байта)
        return derToRaw(derSignature);
    }
    
    /**
     * Конвертация DER подписи в raw формат (R||S)
     * DER: 0x30 [total-length] 0x02 [r-length] [r] 0x02 [s-length] [s]
     * Raw: [r (32 bytes)] [s (32 bytes)]
     */
    private static byte[] derToRaw(byte[] derSignature) {
        int offset = 0;
        
        // Пропускаем 0x30 и длину
        if (derSignature[offset++] != 0x30) {
            throw new IllegalArgumentException("Invalid DER signature");
        }
        
        // Пропускаем длину (может быть 1 или 2 байта)
        int length = derSignature[offset++] & 0xFF;
        if (length > 127) {
            offset += (length & 0x7F);
        }
        
        // Читаем R
        if (derSignature[offset++] != 0x02) {
            throw new IllegalArgumentException("Invalid DER signature - expected INTEGER for R");
        }
        int rLength = derSignature[offset++] & 0xFF;
        byte[] r = new byte[rLength];
        System.arraycopy(derSignature, offset, r, 0, rLength);
        offset += rLength;
        
        // Читаем S
        if (derSignature[offset++] != 0x02) {
            throw new IllegalArgumentException("Invalid DER signature - expected INTEGER for S");
        }
        int sLength = derSignature[offset++] & 0xFF;
        byte[] s = new byte[sLength];
        System.arraycopy(derSignature, offset, s, 0, sLength);
        
        // Конвертируем в 32-байтовые значения
        byte[] rawSignature = new byte[64];
        
        // Копируем R (с выравниванием до 32 байт)
        r = trimLeadingZeros(r, 32);
        System.arraycopy(r, 0, rawSignature, 32 - r.length, r.length);
        
        // Копируем S (с выравниванием до 32 байт)
        s = trimLeadingZeros(s, 32);
        System.arraycopy(s, 0, rawSignature, 64 - s.length, s.length);
        
        return rawSignature;
    }
    
    /**
     * Удаление лидирующих нулей и выравнивание до нужной длины
     */
    private static byte[] trimLeadingZeros(byte[] bytes, int targetLength) {
        // Находим первый ненулевой байт
        int start = 0;
        while (start < bytes.length - 1 && bytes[start] == 0) {
            start++;
        }
        
        int length = bytes.length - start;
        
        if (length == targetLength) {
            if (start == 0) {
                return bytes;
            }
            byte[] result = new byte[length];
            System.arraycopy(bytes, start, result, 0, length);
            return result;
        } else if (length < targetLength) {
            // Добавляем лидирующие нули
            byte[] result = new byte[targetLength];
            System.arraycopy(bytes, start, result, targetLength - length, length);
            return result;
        } else {
            // Обрезаем до нужной длины
            byte[] result = new byte[targetLength];
            System.arraycopy(bytes, start + length - targetLength, result, 0, targetLength);
            return result;
        }
    }
    
    /**
     * Base64url кодирование (без padding)
     */
    private static String base64UrlEncode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }
    
    /**
     * Сброс кэшированных ключей (для принудительной регенерации)
     */
    public static synchronized void resetKeys() {
        cachedKeyPair = null;
        cachedJwkJson = null;
        logger.info("DPoP keys reset");
    }
    
    /**
     * Проверка что ключи инициализированы
     */
    public static boolean hasKeys() {
        return cachedKeyPair != null;
    }
}
