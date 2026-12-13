package io.github.kid141252010.fantastic.apple.runtime;
import io.github.kid141252010.fantastic.apple.runtime.IAppleRuntimeCallback;
import android.os.ParcelFileDescriptor;

interface IAppleRuntimeService {
    void registerCallback(IAppleRuntimeCallback callback);
    void unregisterCallback(IAppleRuntimeCallback callback);
    void probe();
    void logout();
    int getRuntimeState();
    int[] sessionDiagnostics();
    String openLease(String consumer);
    void closeLease(String leaseId);
    String login(String username, String password, String requestId);
    boolean answerChallenge(long id, int selectedButton, in String[] values, boolean dismissed,
        long epoch, long generation);
    void invalidateSession(long epoch, long generation);
    void cancelLoginRequest(String requestId);
    String accountTransport(long epoch, long generation, String accountKey);
    String manifest(String adamId, boolean download, long epoch, long generation, String accountKey);
    ParcelFileDescriptor allocateSharedMemory(int byteCount);
    void decrypt(in ParcelFileDescriptor memory, int byteCount, in int[] offsets, in int[] sizes,
        in String[] adamIds, in String[] keyUris, in byte[] sampleMetadata, String authorizationAdamId,
        boolean download, long epoch, long generation, String accountKey);
}
