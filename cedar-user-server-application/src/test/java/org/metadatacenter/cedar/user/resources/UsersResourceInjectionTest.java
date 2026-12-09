package org.metadatacenter.cedar.user.resources;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The resource reads the service the application injects through a guard, so a request served before the
 * injection fails with a message naming what is missing rather than a null dereference.
 */
class UsersResourceInjectionTest {

  @Test
  void anInjectedServiceIsReturned() {
    Object service = new Object();
    Assertions.assertSame(service, UsersResource.injected(service, "userService"));
  }

  @Test
  void aMissingServiceIsNamed() {
    IllegalStateException e = Assertions.assertThrows(IllegalStateException.class,
        () -> UsersResource.injected(null, "userService"));
    Assertions.assertEquals("The user server's userService was not injected", e.getMessage());
  }
}
