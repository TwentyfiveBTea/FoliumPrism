package io.foliumprism.workspace.access;

import io.foliumprism.execution.isolation.WorkerIsolation;
import io.foliumprism.workspace.exception.WorkspaceException;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.DENIED;

/**
 * 分析绑定隔离会话，独立清单仅可读取另行授权的外置描述。每次访问前后均复验当次授权
 */
record GuardedFileAccess(SecureFileAccess files, WorkerIsolation.Session session, Runnable check,
                         Path descriptor) implements SecureFileAccess {

    GuardedFileAccess(SecureFileAccess files, WorkerIsolation.Session session) {
        this(files, session, session::check, null);
    }

    @Override
    public List<Identity> inspect(DirectoryRequest request) throws WorkspaceException {
        check.run();
        if (session == null && (request.writable || request.createSubdirectory)) {
            throw new WorkspaceException(DENIED);
        }
        List<Identity> chain = files.inspect(request);
        check.run();
        return chain;
    }

    @Override
    public Entry lookup(Lookup request) throws WorkspaceException {
        check.run();
        Entry entry = files.lookup(request);
        check.run();
        return entry;
    }

    @Override
    public ByteBuffer read(ReadRequest request) throws WorkspaceException {
        check.run();
        if (session == null && (descriptor == null || !descriptor.getParent().equals(request.root)
                || !descriptor.getFileName().equals(request.relative))) {
            throw new WorkspaceException(DENIED);
        }
        ByteBuffer bytes = files.read(request);
        check.run();
        return bytes;
    }

    @Override
    public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
        check.run();
        files.list(request, directory, new Visitor() {

            @Override
            public void check() {
                check.run();
                visitor.check();
            }

            @Override
            public void visit(String name) throws WorkspaceException {
                check.run();
                visitor.visit(name);
            }
        });
        check.run();
    }
}
