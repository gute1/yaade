import { FunctionComponent } from 'react';

import BrandingProvider, { BrandingContext } from './BrandingContext';
import UserProvider, { UserContext } from './UserContext';

const ContextProvider: FunctionComponent = ({ children }) => {
  return (
    <BrandingProvider>
      <UserProvider>{children}</UserProvider>
    </BrandingProvider>
  );
};

export { BrandingContext, UserContext };

export default ContextProvider;
