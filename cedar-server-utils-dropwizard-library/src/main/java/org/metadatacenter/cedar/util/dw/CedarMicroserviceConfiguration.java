package org.metadatacenter.cedar.util.dw;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.core.Configuration;

import java.util.Optional;

@SuppressWarnings("NullAway.Init")
public class CedarMicroserviceConfiguration extends Configuration {

  private Integer testPort;

  @JsonProperty("testPort")
  public Optional<Integer> getTestPort() {
    return Optional.ofNullable(this.testPort);
  }
}
