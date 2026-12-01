package kr.nospo.support;

public interface PrivateImageStorage {
    boolean enabled();

    void put(String key, byte[] png);

    byte[] get(String key);

    void delete(String key);
}
