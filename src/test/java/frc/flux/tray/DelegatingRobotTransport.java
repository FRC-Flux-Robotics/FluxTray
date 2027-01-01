package frc.flux.tray;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * Reusable test {@link RobotTransport} wrapper delegating to a dynamic {@link Supplier} so
 * multi-robot and fault-injection tests never repeat anonymous {@code RobotTransport}
 * implementations.
 */
class DelegatingRobotTransport implements RobotTransport {

  private final Supplier<? extends RobotTransport> delegateSupplier;

  DelegatingRobotTransport(RobotTransport delegate) {
    Objects.requireNonNull(delegate, "delegate must not be null");
    this.delegateSupplier = () -> delegate;
  }

  DelegatingRobotTransport(Supplier<? extends RobotTransport> delegateSupplier) {
    this.delegateSupplier =
        Objects.requireNonNull(delegateSupplier, "delegateSupplier must not be null");
  }

  protected final RobotTransport delegate() {
    return delegateSupplier.get();
  }

  @Override
  public String platform() {
    return delegate().platform();
  }

  @Override
  public String remoteHomeDir() {
    return delegate().remoteHomeDir();
  }

  @Override
  public boolean isReachable() {
    return delegate().isReachable();
  }

  @Override
  public boolean isReachable(Duration timeout) {
    return delegate().isReachable(timeout);
  }

  @Override
  public String activeHost() {
    return delegate().activeHost();
  }

  @Override
  public List<String> candidateHosts() {
    return delegate().candidateHosts();
  }

  @Override
  public void preferHost(String host) {
    delegate().preferHost(host);
  }

  @Override
  public boolean pinDiscoveredHost(Duration timeout) {
    return delegate().pinDiscoveredHost(timeout);
  }

  @Override
  public void pinHost(String host) {
    delegate().pinHost(host);
  }

  @Override
  public void unpinHost() {
    delegate().unpinHost();
  }

  @Override
  public String pinnedHost() {
    return delegate().pinnedHost();
  }

  @Override
  public void abortActiveOperations() {
    delegate().abortActiveOperations();
  }

  @Override
  public void setTransferByteListener(LongConsumer listener) {
    delegate().setTransferByteListener(listener);
  }

  @Override
  public ExecResult exec(String remoteCommand, byte[] stdin, Duration timeout) throws IOException {
    return delegate().exec(remoteCommand, stdin, timeout);
  }

  @Override
  public ExecResult put(Path localFile, String remotePath, String preCommand, Duration timeout)
      throws IOException {
    return delegate().put(localFile, remotePath, preCommand, timeout);
  }

  @Override
  public ExecResult get(
      String remotePath, Path localTargetFile, String preCommand, Duration timeout)
      throws IOException {
    return delegate().get(remotePath, localTargetFile, preCommand, timeout);
  }
}
