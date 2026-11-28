package com.gt.cloud;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内存版云盘：目录由文件路径推导，按路径记上传次数与顺序，供同步测试复用。
 *
 * 行为对齐坚果云那类 WebDAV：{@code listFiles} 只列当前层，目录项由路径前缀推导；
 * 没有真实网络，测试只关心「传了什么、传了几次、顺序如何」。
 */
public class InMemoryCloudProvider implements CloudStorageProvider {

    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final Map<String, Long> times = new LinkedHashMap<>();
    private final Map<String, Integer> uploads = new HashMap<>();
    private final List<String> uploadOrder = new ArrayList<>();
    private int deletes;
    private boolean failUploads;

    /** 模拟云端限流/故障：仍然记录尝试次数，但不落盘、返回失败。 */
    public void setFailUploads(boolean failUploads) {
        this.failUploads = failUploads;
    }

    public void put(String path, byte[] data, long modified) {
        files.put(path, data);
        times.put(path, modified);
    }

    public int uploadCount(String path) {
        return uploads.getOrDefault(path, 0);
    }

    public int uploadCount() {
        return uploadOrder.size();
    }

    public int indexUpload(String path) {
        return uploadOrder.indexOf(path);
    }

    public int deleteCount() {
        return deletes;
    }

    @Override
    public boolean upload(String remotePath, byte[] data) {
        uploads.merge(remotePath, 1, Integer::sum);
        uploadOrder.add(remotePath);
        if (failUploads) {
            return false;
        }
        files.put(remotePath, data);
        times.put(remotePath, System.currentTimeMillis());
        return true;
    }

    @Override
    public byte[] download(String remotePath) {
        return files.get(remotePath);
    }

    @Override
    public boolean delete(String remotePath) {
        deletes++;
        files.remove(remotePath);
        times.remove(remotePath);
        return true;
    }

    @Override
    public boolean exists(String remotePath) {
        return files.containsKey(remotePath);
    }

    @Override
    public List<CloudFileInfo> listFiles(String remoteDir) {
        List<CloudFileInfo> out = new ArrayList<>();
        String prefix = remoteDir.isEmpty() ? "" : remoteDir + "/";
        List<String> seen = new ArrayList<>();
        for (String path : files.keySet()) {
            if (!path.startsWith(prefix)) {
                continue;
            }
            String rest = path.substring(prefix.length());
            int slash = rest.indexOf('/');
            String name = slash < 0 ? rest : rest.substring(0, slash);
            if (seen.contains(name)) {
                continue;
            }
            seen.add(name);
            out.add(new CloudFileInfo(prefix + name, name, 0, times.getOrDefault(path, 0L), slash >= 0));
        }
        return out;
    }

    @Override
    public List<CloudFileInfo> listFilesRecursive(String remoteDir) {
        List<CloudFileInfo> out = new ArrayList<>();
        String prefix = remoteDir.isEmpty() ? "" : remoteDir + "/";
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            if (!e.getKey().startsWith(prefix)) {
                continue;
            }
            String name = e.getKey().substring(e.getKey().lastIndexOf('/') + 1);
            out.add(new CloudFileInfo(e.getKey(), name, e.getValue().length,
                    times.getOrDefault(e.getKey(), 0L), false));
        }
        return out;
    }

    @Override
    public boolean createDirectory(String remotePath) {
        return true;
    }

    @Override
    public CloudFileInfo getFileInfo(String remotePath) {
        byte[] data = files.get(remotePath);
        if (data == null) {
            return null;
        }
        String name = remotePath.substring(remotePath.lastIndexOf('/') + 1);
        return new CloudFileInfo(remotePath, name, data.length, times.getOrDefault(remotePath, 0L), false);
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public String getProviderName() {
        return "memory";
    }

    @Override
    public String getSyncRootUrl() {
        return "memory://";
    }
}