import React from 'react';
import type { ReactNode } from 'react';
import { Space } from 'antd';

type Props = {
  label: ReactNode;
  actions: ReactNode;
};

const FieldLabelWithActions: React.FC<Props> = ({ label, actions }) => (
  <div
    style={{
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'space-between',
      width: '100%',
      gap: 8,
    }}
  >
    <span style={{ minWidth: 0 }}>{label}</span>
    <Space size={4} style={{ flexShrink: 0 }}>
      {actions}
    </Space>
  </div>
);

export default FieldLabelWithActions;
