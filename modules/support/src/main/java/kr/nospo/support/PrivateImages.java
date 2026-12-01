package kr.nospo.support;

import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public class PrivateImages {
    private final PrivateImageStorage storage;

    public PrivateImages(PrivateImageStorage storage) {
        this.storage = storage;
    }

    public String upload(String prefix, byte[] png) {
        if (!storage.enabled()) return null;
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Private image writes require a database transaction");
        }
        String key = "private/" + prefix + "/" + UUID.randomUUID() + ".bin";
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    try {
                        storage.delete(key);
                    } catch (RuntimeException failure) {
                        LoggerFactory.getLogger(PrivateImages.class)
                                .warn("Could not remove rolled-back private image {}", key);
                    }
                }
            }
        });
        storage.put(key, png);
        return key;
    }

    public byte[] read(String key, byte[] legacyPng) {
        return key == null ? legacyPng : storage.get(key);
    }
}
