package io.foliumprism.workspace.access;

import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * 在真实临时目录的指定访问边界触发替换、取消等可复现事件
 */
class ForwardingFileAccess implements SecureFileAccess {

    private final SecureFileAccess delegate;

    ForwardingFileAccess() throws WorkspaceException {
        delegate = FileAccessProvider.current();
    }

    @Override
    public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
        return delegate.inspect(request);
    }

    @Override
    public ByteBuffer read(ReadRequest request) throws WorkspaceException {
        return delegate.read(request);
    }

    @Override
    public Entry lookup(Lookup request) throws WorkspaceException {
        return delegate.lookup(request);
    }

    @Override
    public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
        delegate.list(request, directory, visitor);
    }
}
